package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.BrokerCoverageDto;
import hr.porezno.taxapp.dto.CapitalIncomeYearDto;
import hr.porezno.taxapp.dto.UploadBatchDto;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import hr.porezno.taxapp.parser.ParseResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Dividende/kamate, pokrivenost uploadova, preklapanje Revolut formata i razdoblje uploada. */
class CapitalIncomeAndUploadsTest {

    private final CapitalIncomeService capitalIncome = new CapitalIncomeService();
    private final CoverageService coverage = new CoverageService();
    private final RevolutOverlapDetector overlap = new RevolutOverlapDetector();

    private static Transaction income(TransactionType type, BrokerType broker, LocalDateTime at, String net, String wht) {
        return Transaction.builder()
                .externalId(type + at.toString()).broker(broker).type(type).ticker("X").dateTime(at)
                .totalEur(new BigDecimal(net))
                .withholdingTaxEur(wht == null ? null : new BigDecimal(wht))
                .exchangeRateToEur(BigDecimal.ONE)
                .build();
    }

    @Test
    void dividendaSStranimPorezomVecimOd12PostoNemaDoplate() {
        // bruto 1.00, US porez 30% = 0.30 >= hrvatskih 0.12 -> nista za platiti
        var d = income(TransactionType.DIVIDEND, BrokerType.TRADING212, LocalDateTime.of(2026, 4, 24, 17, 0), "0.70", "0.30");

        CapitalIncomeYearDto y = capitalIncome.calculate(List.of(d)).get(0);

        assertEquals(0, new BigDecimal("1.00").compareTo(y.dividendsGrossEur()));
        assertEquals(0, new BigDecimal("0.12").compareTo(y.dividendTaxHrEur()));
        assertEquals(0, new BigDecimal("0.12").compareTo(y.foreignTaxCreditEur()), "uracunava se najvise hrvatski porez");
        assertEquals(0, BigDecimal.ZERO.compareTo(y.dividendTaxDueEur()));
    }

    @Test
    void dividendaBezStranogPorezaIKamatePlacaju12Posto() {
        var d = income(TransactionType.DIVIDEND, BrokerType.TRADING212, LocalDateTime.of(2026, 5, 1, 10, 0), "10.00", "0");
        var i1 = income(TransactionType.INTEREST, BrokerType.TRADING212, LocalDateTime.of(2026, 5, 2, 2, 0), "3.00", null);
        var i2 = income(TransactionType.INTEREST, BrokerType.TRADING212, LocalDateTime.of(2026, 5, 3, 2, 0), "2.00", null);

        CapitalIncomeYearDto y = capitalIncome.calculate(List.of(d, i1, i2)).get(0);

        assertEquals(0, new BigDecimal("1.20").compareTo(y.dividendTaxDueEur()));
        assertEquals(0, new BigDecimal("5.00").compareTo(y.interestEur()));
        assertEquals(0, new BigDecimal("0.60").compareTo(y.interestTaxDueEur()));
        assertEquals(0, new BigDecimal("1.80").compareTo(y.totalTaxDueEur()));
        assertEquals(0, new BigDecimal("5.00").compareTo(y.interestByBroker().get(BrokerType.TRADING212)));
    }

    @Test
    void nepoznatPorezPoOdbitkuSeNaglasava() {
        var d = income(TransactionType.DIVIDEND, BrokerType.REVOLUT, LocalDateTime.of(2026, 3, 27, 19, 0), "0.02", null);

        CapitalIncomeYearDto y = capitalIncome.calculate(List.of(d)).get(0);

        assertFalse(y.dividends().get(0).withholdingKnown());
        assertTrue(y.notes().stream().anyMatch(n -> n.contains("nema podatak o porezu")));
    }

    @Test
    void godineSeOdvajajuIKupnjeSeIgnoriraju() {
        var d25 = income(TransactionType.INTEREST, BrokerType.TRADING212, LocalDateTime.of(2025, 12, 31, 23, 0), "1", null);
        var d26 = income(TransactionType.INTEREST, BrokerType.TRADING212, LocalDateTime.of(2026, 1, 1, 1, 0), "2", null);
        var buy = income(TransactionType.BUY, BrokerType.TRADING212, LocalDateTime.of(2026, 1, 1, 1, 0), "100", null);

        List<CapitalIncomeYearDto> years = capitalIncome.calculate(List.of(d25, d26, buy));

        assertEquals(List.of(2025, 2026), years.stream().map(CapitalIncomeYearDto::year).toList());
        assertEquals(0, new BigDecimal("2.00").compareTo(years.get(1).interestEur()));
    }

    private static UploadBatchDto upload(BrokerType broker, String from, String to) {
        return new UploadBatchDto(1L, broker, "f.csv", LocalDateTime.now(), LocalDate.parse(from), LocalDate.parse(to),
                "X", 1, 1, 0, 1, 1);
    }

    @Test
    void pokrivenostSpajaSusjednaRazdobljaIPokazujePraznine() {
        List<BrokerCoverageDto> c = coverage.build(List.of(
                upload(BrokerType.TRADING212, "2026-01-01", "2026-12-18"),
                upload(BrokerType.TRADING212, "2025-01-01", "2025-12-31"),
                upload(BrokerType.REVOLUT, "2024-01-01", "2024-06-30"),
                upload(BrokerType.REVOLUT, "2025-01-01", "2025-12-31")));

        BrokerCoverageDto t212 = c.stream().filter(x -> x.broker() == BrokerType.TRADING212).findFirst().orElseThrow();
        assertEquals(1, t212.periods().size(), "31. 12. 2025. i 1. 1. 2026. se nastavljaju");
        assertTrue(t212.gaps().isEmpty());
        assertEquals(LocalDate.of(2025, 1, 1), t212.from());

        BrokerCoverageDto rev = c.stream().filter(x -> x.broker() == BrokerType.REVOLUT).findFirst().orElseThrow();
        assertEquals(1, rev.gaps().size());
        assertEquals(LocalDate.of(2024, 7, 1), rev.gaps().get(0).from());
        assertEquals(LocalDate.of(2024, 12, 31), rev.gaps().get(0).to());

        assertTrue(coverage.shortfallHint(t212, LocalDate.of(2026, 3, 1)).contains("prije 1. 1. 2025."));
        assertTrue(coverage.shortfallHint(rev, LocalDate.of(2025, 5, 1)).contains("od 1. 7. 2024. do 31. 12. 2024."));
        assertEquals("", coverage.shortfallHint(null, LocalDate.of(2025, 5, 1)));
    }

    private static Transaction revolut(String id, TransactionType type, String ticker, LocalDateTime at) {
        return Transaction.builder().externalId(id).broker(BrokerType.REVOLUT).type(type).ticker(ticker).dateTime(at).build();
    }

    @Test
    void revolutTaxReportIPovijestIsteProdajeSePreklapaju() {
        var taxReportSell = revolut("REVOLUT:SELL:REV-LOT:US88:2024-12-04:2025-12-15:1", TransactionType.SELL, "TSLA",
                LocalDateTime.of(2025, 12, 15, 0, 0));
        var historySell = revolut("REVOLUT:TX:2025-12-15T14:31:03Z:SELL:TSLA:1:487", TransactionType.SELL, "tsla",
                LocalDateTime.of(2025, 12, 15, 15, 31));
        var otherTicker = revolut("REVOLUT:TX:2025-12-15T14:31:03Z:SELL:MSTR:1:5", TransactionType.SELL, "MSTR",
                LocalDateTime.of(2025, 12, 15, 15, 31));
        var sameFormat = revolut("REVOLUT:TX:2025-12-16T10:00:00Z:SELL:TSLA:2:9", TransactionType.SELL, "TSLA",
                LocalDateTime.of(2025, 12, 16, 11, 0));

        assertEquals(1, overlap.find(List.of(taxReportSell), List.of(historySell, otherTicker)).size());
        assertTrue(overlap.find(List.of(otherTicker), List.of(historySell, sameFormat)).isEmpty(), "isti format nije preklapanje");
        assertTrue(overlap.find(List.of(taxReportSell), List.of(otherTicker)).isEmpty());

        List<Transaction> stored = List.of(taxReportSell, historySell, sameFormat);
        List<RevolutOverlapDetector.Overlap> found = overlap.find(stored, stored);
        assertEquals(2, found.size(), "prodaje 15. i 16. 12. iz povijesti obje su unutar 1 dana od Tax Report prodaje");
        assertTrue(RevolutOverlapDetector.summarize(found).contains("TSLA prodaja 15. 12. 2025."));
    }

    @Test
    void razdobljeUploadaIzImenaDatotekeIPrepoznatihDatuma() {
        ParseResult pr = new ParseResult();
        pr.observeDate(LocalDate.of(2025, 2, 1));
        pr.observeDate(LocalDate.of(2025, 12, 29));

        LocalDate[] p = UploadService.period("from_2025-01-01_to_2025-12-31_MTc5.csv", pr, List.of());
        assertEquals(LocalDate.of(2025, 1, 1), p[0]);
        assertEquals(LocalDate.of(2025, 12, 31), p[1]);

        LocalDate[] noName = UploadService.period("Revolut - 2026.csv", pr, List.of());
        assertEquals(LocalDate.of(2025, 2, 1), noName[0]);

        ParseResult empty = new ParseResult();
        var tx = Transaction.builder().dateTime(LocalDateTime.of(2024, 5, 5, 10, 0)).build();
        LocalDate[] fromTx = UploadService.period(null, empty, List.of(tx));
        assertEquals(LocalDate.of(2024, 5, 5), fromTx[0]);
        assertEquals(LocalDate.of(2024, 5, 5), fromTx[1]);
    }
}
