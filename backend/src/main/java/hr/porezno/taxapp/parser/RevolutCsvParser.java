package hr.porezno.taxapp.parser;

import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import hr.porezno.taxapp.service.HnbExchangeRateService;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parsira Revolut "Tax Report" CSV export (Trading -> Statements -> Tax Report).
 *
 * Za razliku od Trading212/IBKR, ovaj export NE daje sirov niz pojedinacnih
 * BUY/SELL transakcija - Revolut vec sam interno upari kupnje i prodaje pa
 * izvjestaj sadrzi VISE SEKCIJA odvojenih praznim retkom, svaka s vlastitim
 * naslovom i zaglavljem kolona, npr.:
 *
 *   Income from Sells
 *   Date acquired,Date sold,Symbol,Security name,ISIN,Country,Quantity,Cost basis,Gross proceeds,Gross PnL,Currency
 *   2024-12-04,2025-12-15,TSLA,Tesla,US88160R1014,US,0.00886585,3.13,4.16,1.03,USD
 *   ...
 *
 *   Other income & fees
 *   Date,Symbol,Security name,ISIN,Country,Gross amount,Withholding tax,Net Amount,Currency
 *   2026-03-27,GRMN,Garmin dividend,CH0114405324,CH,0.01,$0,€0.01,EUR
 *
 * Za "Income from Sells" retke, svaki redak vec IMA tocan datum stjecanja i
 * datum prodaje - pretvaramo ga u sintetski BUY (na datum stjecanja, iznos =
 * Cost basis) + SELL (na datum prodaje, iznos = Gross proceeds) par, s
 * zajednickim "lotGroupKey" koji garantira da FIFO ovaj par upari SAMO sam sa
 * sobom (vidi Transaction.lotGroupKey i FifoMatchingService).
 *
 * NAPOMENA O VALUTI: iznosi (Cost basis, Gross proceeds, Net Amount) su cesto
 * u IZVORNOJ valuti (npr. USD), ne EUR - pretvaraju se u EUR preko
 * HnbExchangeRateService (HNB srednji tecaj na dan transakcije). Ako
 * konverzija ne uspije (HNB nedostupan i sl.), koristi se sirov iznos kao
 * fallback, a Transaction.exchangeRateToEur se postavlja na ZERO kao signal
 * "konverzija nije uspjela" - ReportController to koristi za upozorenje.
 *
 * NAPOMENA: format je poznat samo iz ovog jednog stvarnog uzorka (djelomican
 * export) - ako puni godisnji export ima dodatne sekcije (npr. "Income from
 * Interest", "Custody fee" i sl.), nepoznate sekcije se trenutno TIHO
 * PRESKACU (ne bacaju gresku) dok se ne vide njihovi stvarni nazivi/kolone.
 *
 * DRUGI FORMAT - povijest transakcija (Account statement / transakcije s
 * racuna): jedna tablica bez sekcija, prepoznaje se po zaglavlju:
 *
 *   Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
 *   2026-03-23T13:32:31.009Z,GRMN,SELL - MARKET,0.0287953,USD 237.19,USD 6.82,USD,1.1616
 *   2026-03-27T18:13:46.636523Z,GRMN,DIVIDEND,,,USD 0.02,USD,1.1534
 *   2026-04-06T09:05:08.072933Z,,CASH WITHDRAWAL,,,USD -6.86,USD,1.1587
 *
 * Ovdje su BUY i SELL sirovi (kao kod Trading212), pa ih FIFO upari sam - zato
 * za tocan obracun treba export CIJELE povijesti (od prve kupnje), ne samo
 * godine prodaje; inace prodaja nema kupnju i zavrsi kao "Shortfall" upozorenje.
 * Export nema ISIN, pa se FIFO grupira po tickeru. "FX Rate" je Revolutov tecaj
 * i ne koristi se - iznos se pretvara po HNB srednjem tecaju na dan transakcije
 * (po zagrebackom vremenu), isto kao kod ostalih brokera. "Total Amount" se
 * uzima kao neto iznos (s naknadom), a DIVIDEND kao neto dividenda.
 * Redci bez tickera (CASH TOP-UP, CASH WITHDRAWAL, CUSTODY FEE...) namjerno se
 * preskacu; nepoznati tipovi S tickerom (split, transfer, korekcija poreza...)
 * idu u karantenu jer mogu mijenjati poziciju ili iznos.
 *
 * Isti period NE uploadati u oba formata: Tax Report lotovi i sirove BUY/SELL
 * transakcije imaju razlicite externalId-eve, pa bi se ista prodaja brojala dvaput.
 */
@Component
public class RevolutCsvParser implements StatementParser {

    private final HnbExchangeRateService exchangeRateService;

    public RevolutCsvParser(HnbExchangeRateService exchangeRateService) {
        this.exchangeRateService = exchangeRateService;
    }

    static final ZoneId ZAGREB = ZoneId.of("Europe/Zagreb");

    /** Oznake formata (ParseResult.sourceFormat) - koristi ih i RevolutOverlapDetector. */
    public static final String SOURCE_HISTORY = "REVOLUT_HISTORY";
    public static final String SOURCE_TAX_REPORT = "REVOLUT_TAX_REPORT";

    @Override
    public ParseResult parse(InputStream inputStream) throws IOException {
        ParseResult result = new ParseResult();

        List<String> lines = readLines(inputStream);
        if (isTransactionHistory(lines)) {
            result.setSourceFormat(SOURCE_HISTORY);
            parseTransactionHistory(lines, result);
            return result;
        }
        result.setSourceFormat(SOURCE_TAX_REPORT);

        List<List<String>> blocks = splitIntoBlocks(lines);

        int rowIndex = 1;
        for (List<String> block : blocks) {
            if (block.isEmpty()) continue;
            String title = block.get(0).trim();
            if (block.size() < 2) continue; // nema ni zaglavlja ni podataka

            String normalizedTitle = title.toLowerCase();
            List<String> rest = block.subList(1, block.size());

            if (normalizedTitle.startsWith("income from sells")) {
                rowIndex = parseIncomeFromSells(rest, result, rowIndex);
            } else if (normalizedTitle.startsWith("other income")) {
                rowIndex = parseOtherIncome(rest, result, rowIndex);
            } else {
                // Nepoznata sekcija (npr. "Income from Interest", "Custody fee") -
                // nije jos videna u stvarnom exportu pa se ne obraduje, ali
                // korisnik treba znati da postoji i da je preskocena.
                result.addSkipped(rowIndex, title, "Nepoznata sekcija u Revolut izvjestaju - preskocena (" + rest.size() + " redaka).");
            }
        }

        return result;
    }

    /** Cita sve retke; skida UTF-8 BOM s prvog retka (inace bi prvi stupac bio "\uFEFFDate"). */
    private List<String> readLines(InputStream inputStream) throws IOException {
        List<String> lines = new ArrayList<>();
        // Bez try-with-resources: parser ne smije zatvoriti predani InputStream (vidi StatementParser).
        BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (lines.isEmpty() && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            lines.add(line);
        }
        return lines;
    }

    /** Povijest transakcija ima jedno zaglavlje s Ticker, Type i Total Amount (Tax Report pocinje naslovom sekcije). */
    private boolean isTransactionHistory(List<String> lines) {
        String header = lines.stream().filter(l -> !l.isBlank()).findFirst().orElse("");
        Set<String> columns = new HashSet<>();
        for (String col : header.split(",")) {
            columns.add(col.trim().replace("\"", "").toLowerCase(Locale.ROOT));
        }
        return columns.containsAll(List.of("date", "ticker", "type", "total amount"));
    }

    /** Datoteku dijeli na blokove odvojene praznim retkom; svaki blok pocinje naslovom sekcije. */
    private List<List<String>> splitIntoBlocks(List<String> lines) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = new ArrayList<>();

        for (String line : lines) {
            if (line.isBlank()) {
                if (!current.isEmpty()) {
                    blocks.add(current);
                    current = new ArrayList<>();
                }
            } else {
                current.add(line);
            }
        }
        if (!current.isEmpty()) {
            blocks.add(current);
        }
        return blocks;
    }

    private void parseTransactionHistory(List<String> lines, ParseResult result) throws IOException {
        List<String> nonBlank = lines.stream().filter(l -> !l.isBlank()).toList();
        // Dvije identicne transakcije (isti trenutak, tip, ticker, kolicina, iznos) ne smiju se spojiti pri
        // deduplikaciji - redni broj pojavljivanja je stabilan i pri ponovnom uploadu iste datoteke.
        Map<String, Integer> occurrences = new HashMap<>();

        for (CSVRecord record : parseCsvLines(nonBlank)) {
            int rowIndex = (int) record.getRecordNumber();
            String rawType = get(record, "Type");
            String ticker = get(record, "Ticker");
            String typeUpper = rawType == null ? "" : rawType.toUpperCase(Locale.ROOT);
            // Datum svakog retka (i uplata/isplata) odreduje razdoblje koje export pokriva.
            LocalDateTime rowDateTime = parseDateTime(get(record, "Date"));
            if (rowDateTime != null) {
                result.observeDate(rowDateTime.toLocalDate());
            }

            TransactionType type;
            if (typeUpper.startsWith("BUY")) {
                type = TransactionType.BUY;
            } else if (typeUpper.startsWith("SELL")) {
                type = TransactionType.SELL;
            } else if (typeUpper.equals("DIVIDEND")) {
                type = TransactionType.DIVIDEND;
            } else {
                // Bez tickera: uplate/isplate novca, naknade i sl. - nisu transakcije vrijednosnog papira,
                // namjerno se preskacu. S tickerom: nesto se dogodilo s papirom sto parser ne razumije.
                if (ticker != null && typeUpper.contains("SPLIT")) {
                    result.addSkippedCorporateAction(rowIndex, rawContent(record), "Revolut tip '" + rawType + "' za " + ticker
                            + " je split - parser ga ne obraduje automatski. Unesi omjer rucno (gumb \"Unesi split\"), "
                            + "inace FIFO za taj papir nije tocan.",
                            new ParseResult.CorporateActionHint(null, ticker, null,
                                    rowDateTime == null ? null : rowDateTime.toLocalDate()));
                } else if (ticker != null) {
                    result.addSkipped(rowIndex, rawContent(record), "Revolut tip '" + (rawType == null ? "" : rawType)
                            + "' za " + ticker + " nije podrzan (npr. transfer ili korekcija poreza na dividendu) - "
                            + "provjeri FIFO i dividende za taj papir i po potrebi unesi rucno.");
                }
                continue;
            }

            String rawDate = get(record, "Date");
            LocalDateTime dateTime = parseDateTime(rawDate);
            String currency = firstNonNull(get(record, "Currency"), "EUR").toUpperCase(Locale.ROOT);
            BigDecimal total = parseMoneyWithSymbol(get(record, "Total Amount"));
            BigDecimal quantity = parseDecimal(get(record, "Quantity"));
            BigDecimal pricePerShare = parseMoneyWithSymbol(get(record, "Price per share"));

            if (dateTime == null || ticker == null || total == null) {
                result.addSkipped(rowIndex, rawContent(record), "Nedostaje ili je nevaljan 'Date', 'Ticker' ili 'Total Amount'.");
                continue;
            }
            if (type != TransactionType.DIVIDEND && (quantity == null || quantity.signum() == 0)) {
                result.addSkipped(rowIndex, rawContent(record), "Nedostaje ili je nevaljana kolicina ('Quantity').");
                continue;
            }

            BigDecimal amount = total.abs();
            BigDecimal qty = quantity == null ? null : quantity.abs();
            ConversionResult conv = convert(amount, currency, dateTime.toLocalDate());

            String baseId = "REVOLUT:TX:" + rawDate + ":" + type + ":" + ticker + ":"
                    + (qty == null ? "" : qty.toPlainString()) + ":" + amount.toPlainString();
            int occurrence = occurrences.merge(baseId, 1, Integer::sum);
            String externalId = occurrence == 1 ? baseId : baseId + "#" + occurrence;

            result.addTransaction(Transaction.builder()
                    .externalId(externalId)
                    .broker(BrokerType.REVOLUT)
                    .sourceRowIndex(rowIndex)
                    .dateTime(dateTime)
                    .type(type)
                    .ticker(ticker)
                    .quantity(qty)
                    .pricePerShare(pricePerShare == null ? null : pricePerShare.abs())
                    .currency(currency)
                    .exchangeRateToEur(conv.rateUsed())
                    .feesEur(BigDecimal.ZERO)
                    .totalEur(conv.amountEur())
                    .build());
        }
    }

    /** "2026-03-23T13:32:31.009Z" (UTC) -> lokalno vrijeme u Zagrebu; datum odreduje HNB tecaj i porezno razdoblje. */
    private LocalDateTime parseDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim().replace(" ", "T");
        try {
            return OffsetDateTime.parse(t).atZoneSameInstant(ZAGREB).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
            // nije s offsetom - probaj bez
        }
        try {
            return LocalDateTime.parse(t).atOffset(ZoneOffset.UTC).atZoneSameInstant(ZAGREB).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
            // nije ni datum s vremenom - probaj samo datum
        }
        LocalDate date = parseIsoDate(raw);
        return date == null ? null : date.atStartOfDay();
    }

    private int parseIncomeFromSells(List<String> lines, ParseResult result, int rowIndex) throws IOException {
        for (CSVRecord record : parseCsvLines(lines)) {
            LocalDate acquired = parseIsoDate(get(record, "Date acquired"));
            LocalDate sold = parseIsoDate(get(record, "Date sold"));
            String isin = get(record, "ISIN");
            String ticker = get(record, "Symbol");
            String name = get(record, "Security name");
            String currency = firstNonNull(get(record, "Currency"), "EUR");
            BigDecimal quantity = parseDecimal(get(record, "Quantity"));
            BigDecimal costBasis = parseDecimal(get(record, "Cost basis"));
            BigDecimal grossProceeds = parseDecimal(get(record, "Gross proceeds"));

            if (acquired == null || sold == null || quantity == null || costBasis == null || grossProceeds == null) {
                result.addSkipped(rowIndex, rawContent(record),
                        "Nedostaje jedno ili vise obaveznih polja (Date acquired/Date sold/Quantity/Cost basis/Gross proceeds).");
                rowIndex++;
                continue;
            }

            result.observeDate(sold);
            String lotGroupKey = "REV-LOT:" + firstNonNull(isin, ticker) + ":" + acquired + ":" + sold + ":" + quantity;

            ConversionResult buyConv = convert(costBasis, currency, acquired);
            ConversionResult sellConv = convert(grossProceeds, currency, sold);

            BigDecimal pricePerShareBuy = quantity.signum() != 0 ? costBasis.divide(quantity, 8, RoundingMode.HALF_UP) : null;
            BigDecimal pricePerShareSell = quantity.signum() != 0 ? grossProceeds.divide(quantity, 8, RoundingMode.HALF_UP) : null;

            result.addTransaction(Transaction.builder()
                    .externalId("REVOLUT:BUY:" + lotGroupKey)
                    .broker(BrokerType.REVOLUT)
                    .lotGroupKey(lotGroupKey)
                    .sourceRowIndex(rowIndex)
                    .dateTime(acquired.atStartOfDay())
                    .type(TransactionType.BUY)
                    .isin(isin)
                    .ticker(ticker)
                    .name(name)
                    .quantity(quantity)
                    .pricePerShare(pricePerShareBuy)
                    .currency(currency)
                    .exchangeRateToEur(buyConv.rateUsed())
                    .feesEur(BigDecimal.ZERO)
                    .totalEur(buyConv.amountEur())
                    .build());

            result.addTransaction(Transaction.builder()
                    .externalId("REVOLUT:SELL:" + lotGroupKey)
                    .broker(BrokerType.REVOLUT)
                    .lotGroupKey(lotGroupKey)
                    .sourceRowIndex(rowIndex)
                    .dateTime(sold.atStartOfDay())
                    .type(TransactionType.SELL)
                    .isin(isin)
                    .ticker(ticker)
                    .name(name)
                    .quantity(quantity)
                    .pricePerShare(pricePerShareSell)
                    .currency(currency)
                    .exchangeRateToEur(sellConv.rateUsed())
                    .feesEur(BigDecimal.ZERO)
                    .totalEur(sellConv.amountEur())
                    .build());

            rowIndex++;
        }
        return rowIndex;
    }

    private int parseOtherIncome(List<String> lines, ParseResult result, int rowIndex) throws IOException {
        // Dvije identicne dividende istog dana (isti ISIN i iznos) ne smiju se spojiti u jednu pri deduplikaciji -
        // redni broj pojavljivanja unutar datoteke je stabilan i pri ponovnom uploadu iste datoteke.
        java.util.Map<String, Integer> occurrences = new java.util.HashMap<>();
        for (CSVRecord record : parseCsvLines(lines)) {
            LocalDate date = parseIsoDate(get(record, "Date"));
            String isin = get(record, "ISIN");
            String ticker = get(record, "Symbol");
            String name = get(record, "Security name");
            String currency = firstNonNull(get(record, "Currency"), "EUR");
            BigDecimal netAmount = parseMoneyWithSymbol(get(record, "Net Amount"));

            if (date == null || netAmount == null) {
                result.addSkipped(rowIndex, rawContent(record), "Nedostaje 'Date' ili 'Net Amount'.");
                rowIndex++;
                continue;
            }

            result.observeDate(date);
            ConversionResult conv = convert(netAmount, currency, date);
            BigDecimal withholdingEur = withholdingEur(get(record, "Withholding tax"), currency, date);
            if (withholdingEur != null && withholdingEur.signum() < 0) {
                // HNB konverzija poreza po odbitku nije uspjela - cijeli redak ide u karantenu (sentinel ZERO).
                conv = new ConversionResult(conv.amountEur(), BigDecimal.ZERO);
                withholdingEur = null;
            }
            String baseId = "REVOLUT:DIV:" + date + ":" + firstNonNull(isin, ticker) + ":" + netAmount;
            int occurrence = occurrences.merge(baseId, 1, Integer::sum);
            String externalId = occurrence == 1 ? baseId : baseId + "#" + occurrence;

            result.addTransaction(Transaction.builder()
                    .externalId(externalId)
                    .broker(BrokerType.REVOLUT)
                    .sourceRowIndex(rowIndex)
                    .dateTime(date.atStartOfDay())
                    .type(TransactionType.DIVIDEND)
                    .isin(isin)
                    .ticker(ticker)
                    .name(name)
                    .currency(currency)
                    .exchangeRateToEur(conv.rateUsed())
                    .feesEur(BigDecimal.ZERO)
                    .totalEur(conv.amountEur())
                    .withholdingTaxEur(withholdingEur)
                    .build());

            rowIndex++;
        }
        return rowIndex;
    }

    /**
     * Pretvara iznos u EUR preko HNB tecaja na dani datum. Ako konverzija ne
     * uspije, vraca SIROV iznos (fallback, bolje netocan broj u UI-ju nego
     * potpuno izgubljen redak) uz rateUsed=ZERO kao signal "nije konvertirano"
     * (ZERO je siguran sentinel jer stvarni tecaj nikad nije 0).
     */
    private ConversionResult convert(BigDecimal amount, String currency, LocalDate date) {
        if ("EUR".equalsIgnoreCase(currency)) {
            return new ConversionResult(amount, BigDecimal.ONE);
        }
        if (amount == null) {
            return new ConversionResult(null, BigDecimal.ZERO);
        }
        BigDecimal rate = exchangeRateService.getRate(currency.toUpperCase(), date);
        if (rate == null || rate.signum() <= 0) {
            return new ConversionResult(amount, BigDecimal.ZERO);
        }
        BigDecimal converted = amount.divide(rate, 6, RoundingMode.HALF_UP);
        return new ConversionResult(converted, rate);
    }

    private record ConversionResult(BigDecimal amountEur, BigDecimal rateUsed) {}

    /**
     * Porez po odbitku iz Tax Reporta ("$0", "€0.15", "0.15") u EUR, apsolutno. Valuta se cita iz simbola
     * ($ USD, € EUR, £ GBP), inace iz stupca Currency. null ako polje ne postoji, -1 ako konverzija ne uspije.
     */
    private BigDecimal withholdingEur(String raw, String defaultCurrency, LocalDate date) {
        BigDecimal amount = parseMoneyWithSymbol(raw);
        if (amount == null) return null;
        amount = amount.abs();
        String cur = defaultCurrency;
        if (raw.contains("$")) cur = "USD";
        else if (raw.contains("€")) cur = "EUR";
        else if (raw.contains("£")) cur = "GBP";
        if (amount.signum() == 0) return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        ConversionResult conv = convert(amount, cur, date);
        if (conv.rateUsed().signum() == 0) return BigDecimal.ONE.negate();
        return conv.amountEur().setScale(4, RoundingMode.HALF_UP);
    }

    private String rawContent(CSVRecord record) {
        return String.join(", ", record);
    }

    private Iterable<CSVRecord> parseCsvLines(List<String> lines) throws IOException {
        String joined = String.join("\n", lines);
        CSVParser parser = CSVFormat.DEFAULT.builder()
                .setHeader()
                .setSkipHeaderRecord(true)
                .setIgnoreHeaderCase(true)
                .setTrim(true)
                .build()
                .parse(new StringReader(joined));
        return parser.getRecords();
    }

    private LocalDate parseIsoDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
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

    /** Skida simbole valute (€, $ i sl.) prije parsiranja - Revolut ih ponekad ulijepi u sam iznos. */
    private BigDecimal parseMoneyWithSymbol(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = raw.trim().replaceAll("[^0-9,.\\-]", "");
        return parseDecimal(cleaned);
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

    private String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }
}
