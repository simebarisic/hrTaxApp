package hr.porezno.taxapp.parser;

import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import hr.porezno.taxapp.service.HnbExchangeRateService;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * Parsira Trading212 "Export" CSV (Menu -> History -> Export) u listu internih
 * Transaction objekata.
 *
 * Trading212 export moze imati blago razlicite nazive kolona ovisno o verziji
 * aplikacije i odabranim kategorijama, npr.:
 *   Action, Time, ISIN, Ticker, Name, No. of shares, Price / share,
 *   Currency (Price / share), Exchange rate, Total, Currency (Total),
 *   Charge amount, Currency (Charge amount), ...
 *
 * Parser namjerno cita kolone po IMENU (ne po poziciji) i tolerira da neke
 * kolone nedostaju, kako bi bio otporniji na manje razlike izmedu verzija.
 *
 * Uz kupnje/prodaje cita i dohodak od kapitala: dividende ("Total" je neto,
 * porez po odbitku iz stupca "Withholding tax") i kamate ("Interest on cash").
 * Uplate, isplate, kartica, cashback i konverzije valute se preskacu.
 */
@Component
public class Trading212CsvParser implements StatementParser {

    /** Trading212 exporta vrijeme u UTC; porezni datum (godina, granica od 2 godine) racuna se po hrvatskom vremenu. */
    static final ZoneId ZAGREB = ZoneId.of("Europe/Zagreb");

    /**
     * Akcije koje mijenjaju kolicinu/trosak pozicije (split, spin-off, spajanje...). Parser ih
     * NE zna obraditi, ali ih ne smije ni tiho odbaciti - idu u karantenu da korisnik zna da
     * FIFO za taj vrijednosni papir moze biti netocan.
     */
    private static final List<String> POSITION_CHANGING_KEYWORDS = List.of(
            "split", "spin", "merger", "distribution", "consolidation", "reverse", "redemption", "conversion of");

    private final HnbExchangeRateService exchangeRateService;

    public Trading212CsvParser(HnbExchangeRateService exchangeRateService) {
        this.exchangeRateService = exchangeRateService;
    }

    private static final Set<String> BUY_ACTIONS = Set.of(
            "market buy", "limit buy", "stop buy", "buy"
    );
    private static final Set<String> SELL_ACTIONS = Set.of(
            "market sell", "limit sell", "stop sell", "sell"
    );
    private static final Set<String> DIVIDEND_ACTIONS = Set.of(
            "dividend (ordinary)", "dividend", "dividend (dividend)", "dividend (tax exempted)"
    );

    @Override
    public ParseResult parse(InputStream inputStream) throws IOException {
        ParseResult result = new ParseResult();
        result.setSourceFormat("TRADING212_CSV");

        try (var reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8);
             CSVParser csvParser = CSVFormat.DEFAULT.builder()
                     .setHeader()
                     .setSkipHeaderRecord(true)
                     .setIgnoreHeaderCase(true)
                     .setTrim(true)
                     .build()
                     .parse(reader)) {

            int rowIndex = 1;
            for (CSVRecord record : csvParser) {
                mapRecord(record, rowIndex, result);
                rowIndex++;
            }
        }
        return result;
    }

    private void mapRecord(CSVRecord record, int rowIndex, ParseResult result) {
        String action = get(record, "Action");
        if (action == null) {
            result.addSkipped(rowIndex, rawContent(record), "Nedostaje 'Action' stupac ili je prazan.");
            return;
        }

        // Datum se cita za SVAKI redak (i uplate/isplate) - raspon datuma je razdoblje koje export pokriva.
        LocalDateTime dateTime = parseDateTime(firstNonNull(get(record, "Time"), get(record, "Time (UTC)")));
        if (dateTime != null) {
            result.observeDate(dateTime.toLocalDate());
        }

        TransactionType type = resolveType(action);
        // Deposit/withdrawal/kartica/cashback i sl. redovi nisu ni transakcije papira ni dohodak od
        // kapitala - ovo je NAMJERNO filtriranje (ocekivano), ne kvaliteta-podataka problem, pa se
        // ne stavlja u karantenu.
        if (type == TransactionType.OTHER) {
            String normalized = action.trim().toLowerCase();
            if (POSITION_CHANGING_KEYWORDS.stream().anyMatch(normalized::contains)) {
                result.addSkippedCorporateAction(rowIndex, rawContent(record), "Korporativna akcija '" + action.trim()
                        + "' mijenja poziciju (kolicinu/nabavnu cijenu) ali parser je ne podrzava - provjeri FIFO za "
                        + "taj vrijednosni papir i unesi split rucno (gumb \"Unesi split\").",
                        new ParseResult.CorporateActionHint(get(record, "ISIN"), get(record, "Ticker"), get(record, "Name"),
                                dateTime == null ? null : dateTime.toLocalDate()));
            }
            return;
        }

        String isin = get(record, "ISIN");
        String ticker = get(record, "Ticker");
        String name = get(record, "Name");
        String currency = firstNonNull(
                get(record, "Currency (Price / share)"),
                get(record, "Currency (Total)"),
                "EUR"
        );

        BigDecimal quantity = parseDecimal(get(record, "No. of shares"));
        BigDecimal pricePerShare = parseDecimal(get(record, "Price / share"));
        BigDecimal exchangeRate = parseDecimalOrDefault(get(record, "Exchange rate"), BigDecimal.ONE);
        BigDecimal fees = sumFees(record);
        BigDecimal totalOriginal = parseDecimal(get(record, "Total"));

        if (dateTime == null) {
            // Bez datuma se transakcija ne moze pouzdano ukljuciti u FIFO obracun
            // (sortiranje/usporedba datuma bi pukla) - red ide u karantenu.
            result.addSkipped(rowIndex, rawContent(record), "Ne mogu parsirati datum/vrijeme (stupac 'Time' ili 'Time (UTC)').");
            return;
        }
        // Kamata nema kolicinu (nije vezana uz papir); kupnja/prodaja/dividenda je moraju imati.
        if (quantity == null && type != TransactionType.INTEREST) {
            result.addSkipped(rowIndex, rawContent(record), "Nedostaje ili je nevaljana kolicina ('No. of shares').");
            return;
        }
        if (totalOriginal == null) {
            result.addSkipped(rowIndex, rawContent(record), "Nedostaje ili je nevaljan ukupan iznos ('Total').");
            return;
        }

        // "Total" je u valuti stupca "Currency (Total)" (valuta racuna). Ako to nije EUR (npr. GBP/USD racun),
        // konvertiramo po HNB tecaju na dan transakcije - inace bi se iznos krivo tretirao kao EUR.
        String totalCurrency = firstNonNull(get(record, "Currency (Total)"), "EUR").toUpperCase();
        LocalDate taxDate = dateTime.toLocalDate();
        BigDecimal totalEur;
        BigDecimal feesEur;
        if ("EUR".equals(totalCurrency)) {
            totalEur = totalOriginal.setScale(4, RoundingMode.HALF_UP);
            feesEur = fees.setScale(4, RoundingMode.HALF_UP);
        } else {
            BigDecimal rate = exchangeRateService.getRate(totalCurrency, taxDate);
            if (rate == null || rate.signum() <= 0) {
                // Sentinel ZERO: ReportController takve transakcije ne sprema nego salje u karantenu.
                totalEur = totalOriginal;
                feesEur = fees;
                exchangeRate = BigDecimal.ZERO;
            } else {
                totalEur = totalOriginal.divide(rate, 4, RoundingMode.HALF_UP);
                feesEur = fees.divide(rate, 4, RoundingMode.HALF_UP);
                exchangeRate = rate;
                currency = totalCurrency;
            }
        }
        if (type == TransactionType.INTEREST) {
            currency = totalCurrency;
        }

        // Dividenda: "Total" je NETO (nakon poreza po odbitku), porez je u stupcu "Withholding tax".
        BigDecimal withholdingEur = null;
        if (type == TransactionType.DIVIDEND) {
            withholdingEur = withholdingTaxEur(record, taxDate);
            if (withholdingEur != null && withholdingEur.signum() < 0) {
                // HNB konverzija poreza po odbitku nije uspjela - isti sentinel kao za iznos.
                exchangeRate = BigDecimal.ZERO;
                withholdingEur = null;
            }
        }

        String externalId = get(record, "ID");
        if (externalId == null) {
            // Bez stabilnog vanjskog ID-a ne mozemo pouzdano deduplicirati pri
            // ponovnom uploadu - koristimo kombinaciju polja kao fallback.
            externalId = String.join("|",
                    String.valueOf(dateTime), String.valueOf(isin), String.valueOf(type),
                    String.valueOf(quantity), String.valueOf(totalEur));
        }
        externalId = "TRADING212:" + externalId;

        result.addTransaction(Transaction.builder()
                .externalId(externalId)
                .broker(BrokerType.TRADING212)
                .sourceRowIndex(rowIndex)
                .dateTime(dateTime)
                .type(type)
                .isin(isin)
                .ticker(ticker)
                .name(type == TransactionType.INTEREST ? action.trim() : name)
                .quantity(quantity)
                .pricePerShare(pricePerShare)
                .currency(currency)
                .exchangeRateToEur(exchangeRate)
                .feesEur(feesEur)
                .totalEur(totalEur)
                .withholdingTaxEur(withholdingEur)
                .build());
    }

    /**
     * Porez po odbitku na dividendu u EUR (apsolutna vrijednost). null ako stupac ne postoji ili je prazan
     * (stariji exporti), -1 kao signal da HNB konverzija nije uspjela.
     */
    private BigDecimal withholdingTaxEur(CSVRecord record, LocalDate date) {
        BigDecimal amount = parseDecimal(get(record, "Withholding tax"));
        if (amount == null) return null;
        amount = amount.abs();
        String cur = firstNonNull(get(record, "Currency (Withholding tax)"), get(record, "Currency (Total)"), "EUR").toUpperCase();
        if ("EUR".equals(cur) || amount.signum() == 0) {
            return amount.setScale(4, RoundingMode.HALF_UP);
        }
        BigDecimal rate = exchangeRateService.getRate(cur, date);
        if (rate == null || rate.signum() <= 0) return BigDecimal.ONE.negate();
        return amount.divide(rate, 4, RoundingMode.HALF_UP);
    }

    private String rawContent(CSVRecord record) {
        return String.join(", ", record);
    }

    private TransactionType resolveType(String action) {
        String normalized = action.trim().toLowerCase();
        if (BUY_ACTIONS.contains(normalized)) return TransactionType.BUY;
        if (SELL_ACTIONS.contains(normalized)) return TransactionType.SELL;
        if (DIVIDEND_ACTIONS.contains(normalized) || normalized.startsWith("dividend")) {
            return TransactionType.DIVIDEND;
        }
        // "Interest on cash", "Lending interest" - kamata je dohodak od kapitala (vidi CapitalIncomeService).
        if (normalized.contains("interest")) {
            return TransactionType.INTEREST;
        }
        return TransactionType.OTHER;
    }

    /** Zbraja sve moguce naknade (charge/transaction/currency conversion fee) ako postoje kolone. */
    private BigDecimal sumFees(CSVRecord record) {
        BigDecimal total = BigDecimal.ZERO;
        for (String col : List.of("Charge amount", "Transaction fee", "Finra fee", "Stamp duty reserve tax", "Currency conversion fee")) {
            BigDecimal val = parseDecimal(get(record, col));
            if (val != null) {
                total = total.add(val.abs());
            }
        }
        return total;
    }

    private LocalDateTime parseDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();

        // "yyyy-MM-dd HH:mm:ss+00:00" (s offsetom) - preracunaj u hrvatsko vrijeme.
        try {
            return OffsetDateTime.parse(trimmed.replace(" ", "T")).atZoneSameInstant(ZAGREB).toLocalDateTime();
        } catch (Exception ignored) {
            // probaj dalje
        }
        // Bez offseta: stupac je "Time (UTC)", pa se pretpostavlja UTC.
        try {
            return LocalDateTime.parse(trimmed.replace(" ", "T")).atOffset(ZoneOffset.UTC)
                    .atZoneSameInstant(ZAGREB).toLocalDateTime();
        } catch (Exception ignored) {
            return null;
        }
    }

    private BigDecimal parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return new BigDecimal(raw.trim().replace(",", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private BigDecimal parseDecimalOrDefault(String raw, BigDecimal fallback) {
        BigDecimal parsed = parseDecimal(raw);
        return parsed != null ? parsed : fallback;
    }

    private String get(CSVRecord record, String column) {
        try {
            if (!record.isMapped(column)) return null;
            String value = record.get(column);
            return (value == null || value.isBlank()) ? null : value.trim();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SafeVarargs
    private <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) return v;
        }
        return null;
    }
}
