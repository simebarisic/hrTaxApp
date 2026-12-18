package hr.porezno.taxapp.parser;

import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import hr.porezno.taxapp.repository.ExchangeRateRepository;
import hr.porezno.taxapp.service.HnbExchangeRateService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Koristi stvaran (djelomican) uzorak Revolut "Tax Report" CSV-a koji je
 * korisnik podijelio - vidi RevolutCsvParser javadoc za detalje formata.
 */
class RevolutCsvParserTest {

    // ExchangeRateRepository mock koji nikad ne vraca kes-hit, tako da svi
    // testovi rade s currency=EUR gdje se konverzija uopce ne pokusava
    // (izbjegavamo stvarne HTTP pozive prema HNB-u u testovima).
    private final RevolutCsvParser parser = new RevolutCsvParser(
            new HnbExchangeRateService(Mockito.mock(ExchangeRateRepository.class), new com.fasterxml.jackson.databind.ObjectMapper())
    );

    private ParseResult parse(String csv) throws IOException {
        return parser.parse(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void parsiraIncomeFromSellsUSintetickiBuyISellPar() throws IOException {
        String csv = """
                Income from Sells
                Date acquired,Date sold,Symbol,Security name,ISIN,Country,Quantity,Cost basis,Gross proceeds,Gross PnL,Currency
                2024-12-04,2025-12-15,TSLA,Tesla,US88160R1014,US,0.00886585,3.13,4.16,1.03,EUR
                """;

        ParseResult result = parse(csv);

        assertEquals(2, result.getTransactions().size(), "jedan redak = jedan BUY + jedan SELL");

        Transaction buy = result.getTransactions().stream().filter(t -> t.getType() == TransactionType.BUY).findFirst().orElseThrow();
        Transaction sell = result.getTransactions().stream().filter(t -> t.getType() == TransactionType.SELL).findFirst().orElseThrow();

        assertEquals(BrokerType.REVOLUT, buy.getBroker());
        assertNotNull(buy.getLotGroupKey());
        assertEquals(buy.getLotGroupKey(), sell.getLotGroupKey(), "BUY i SELL istog retka moraju dijeliti lotGroupKey");
        assertEquals(0, new BigDecimal("3.13").compareTo(buy.getTotalEur()));
        assertEquals(0, new BigDecimal("4.16").compareTo(sell.getTotalEur()));
    }

    @Test
    void dvaLotaIstogDanaImajuRazliciteLotGroupKeyeve() throws IOException {
        // Regresijski test za bug koji smo otkrili: dva razlicita lota istog
        // ISIN-a prodana ISTOG DANA se ne smiju krizno upariti u FIFO-u.
        String csv = """
                Income from Sells
                Date acquired,Date sold,Symbol,Security name,ISIN,Country,Quantity,Cost basis,Gross proceeds,Gross PnL,Currency
                2024-12-20,2025-12-15,TSLA,Tesla,US88160R1014,US,0.59981111,190.53,115.81,-74.72,EUR
                2025-12-15,2025-12-15,TSLA,Tesla,US88160R1014,US,1.01021966,430.00,474.37,44.37,EUR
                """;

        ParseResult result = parse(csv);

        assertEquals(4, result.getTransactions().size());
        List<String> lotKeys = result.getTransactions().stream().map(Transaction::getLotGroupKey).distinct().toList();
        assertEquals(2, lotKeys.size(), "svaki redak treba svoj jedinstveni lotGroupKey");
    }

    @Test
    void parsiraOtherIncomeDividenduSSimbolomValuteUIznosu() throws IOException {
        String csv = """
                Other income & fees
                Date,Symbol,Security name,ISIN,Country,Gross amount,Withholding tax,Net Amount,Currency
                2026-03-27,GRMN,Garmin dividend,CH0114405324,CH,0.01,$0,€0.01,EUR
                """;

        ParseResult result = parse(csv);

        assertEquals(1, result.getTransactions().size());
        Transaction div = result.getTransactions().get(0);
        assertEquals(TransactionType.DIVIDEND, div.getType());
        assertEquals(0, new BigDecimal("0.01").compareTo(div.getTotalEur()), "simbol '€' se mora skinuti prije parsiranja");
    }

    @Test
    void nepotpunRedakIdeUKarantenu() throws IOException {
        String csv = """
                Income from Sells
                Date acquired,Date sold,Symbol,Security name,ISIN,Country,Quantity,Cost basis,Gross proceeds,Gross PnL,Currency
                ,2025-12-15,TSLA,Tesla,US88160R1014,US,0.00886585,3.13,4.16,1.03,EUR
                """;

        ParseResult result = parse(csv);

        assertTrue(result.getTransactions().isEmpty());
        assertEquals(1, result.getSkippedRows().size());
    }

    @Test
    void nepoznataSekcijaIdeUKarantenuAliNeBacaGresku() throws IOException {
        String csv = """
                Income from Interest
                Date,Amount,Currency
                2026-01-01,0.50,EUR
                """;

        ParseResult result = parse(csv);

        assertTrue(result.getTransactions().isEmpty());
        assertEquals(1, result.getSkippedRows().size());
        assertTrue(result.getSkippedRows().get(0).reason().toLowerCase().contains("nepoznata sekcija"));
    }

    // --- Drugi format: povijest transakcija (Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate) ---

    /**
     * Parser s fiksnim HNB tecajem 1.16 USD za 1 EUR (bez HTTP poziva prema HNB-u). Podklasa umjesto
     * Mockito mocka: inline mock konkretne klase ne radi na novijim JDK-ovima (npr. 25).
     */
    private ParseResult parseWithUsdRate(String csv) throws IOException {
        HnbExchangeRateService rates = new HnbExchangeRateService(
                Mockito.mock(ExchangeRateRepository.class), new com.fasterxml.jackson.databind.ObjectMapper()) {
            @Override
            public BigDecimal getRate(String currencyCode, java.time.LocalDate date) {
                return "USD".equals(currencyCode) ? new BigDecimal("1.16") : null;
            }
        };
        return new RevolutCsvParser(rates).parse(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void povijestTransakcijaParsiraProdajeIDividenduAPreskaceIsplateNovca() throws IOException {
        // Stvaran export koji je aplikacija prije odbila ("Nije prepoznata nijedna valjana transakcija").
        String csv = """
                Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
                2026-03-23T13:32:31.009Z,GRMN,SELL - MARKET,0.0287953,USD 237.19,USD 6.82,USD,1.1616
                2026-03-27T18:13:46.636523Z,GRMN,DIVIDEND,,,USD 0.02,USD,1.1534
                2026-04-06T09:05:08.072933Z,,CASH WITHDRAWAL,,,USD -6.86,USD,1.1587
                2026-05-11T17:19:04.810Z,MSTR,SELL - MARKET,3.4949012,USD 193.07,USD 674.76,USD,1.1801
                2026-05-12T18:36:30.695948Z,,CASH WITHDRAWAL,,,USD -674.76,USD,1.1765
                """;

        ParseResult result = parseWithUsdRate(csv);

        assertEquals(3, result.getTransactions().size(), "2 SELL + 1 DIVIDEND; isplate novca se preskacu");
        assertTrue(result.getSkippedRows().isEmpty(), "isplate novca nisu karantena nego namjerno filtriranje");

        Transaction mstr = result.getTransactions().stream().filter(t -> "MSTR".equals(t.getTicker())).findFirst().orElseThrow();
        assertEquals(TransactionType.SELL, mstr.getType());
        assertEquals(BrokerType.REVOLUT, mstr.getBroker());
        assertNull(mstr.getLotGroupKey(), "sirove transakcije FIFO upari sam, bez pred-uparenog lota");
        assertEquals(0, new BigDecimal("3.4949012").compareTo(mstr.getQuantity()));
        assertEquals(0, new BigDecimal("193.07").compareTo(mstr.getPricePerShare()));
        assertEquals("USD", mstr.getCurrency());
        assertEquals(0, new BigDecimal("1.16").compareTo(mstr.getExchangeRateToEur()), "HNB tecaj, ne Revolutov FX Rate");
        assertEquals(0, new BigDecimal("581.689655").compareTo(mstr.getTotalEur()), "674.76 USD / 1.16");
        // 17:19 UTC u svibnju = 19:19 po Zagrebu (CEST)
        assertEquals(LocalDateTime.of(2026, 5, 11, 19, 19, 4, 810_000_000), mstr.getDateTime());

        Transaction dividend = result.getTransactions().stream().filter(t -> t.getType() == TransactionType.DIVIDEND).findFirst().orElseThrow();
        assertEquals("GRMN", dividend.getTicker());
        assertNull(dividend.getQuantity());
        assertEquals(0, new BigDecimal("0.017241").compareTo(dividend.getTotalEur()), "0.02 USD / 1.16");
    }

    @Test
    void povijestTransakcijaKasnoNavecerPoUtcuJeSljedeciDanUZagrebu() throws IOException {
        String csv = """
                Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
                2025-12-31T23:30:00Z,AAPL,BUY - MARKET,1,EUR 200.00,EUR 200.00,EUR,1
                """;

        Transaction buy = parseWithUsdRate(csv).getTransactions().get(0);

        assertEquals(TransactionType.BUY, buy.getType());
        assertEquals(LocalDateTime.of(2026, 1, 1, 0, 30), buy.getDateTime(), "porezno razdoblje i HNB tecaj idu po zagrebackom datumu");
        assertEquals(0, new BigDecimal("200.00").compareTo(buy.getTotalEur()));
    }

    @Test
    void povijestTransakcijaNepodrzaniTipSTickeromIdeUKarantenuANaknadaBezTickeraSePreskace() throws IOException {
        // BOM na pocetku (cest kod CSV-a iz preglednika) ne smije pokvariti prepoznavanje zaglavlja.
        String csv = "\uFEFF" + """
                Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
                2024-06-10T13:00:00Z,NVDA,BUY - LIMIT,2,"EUR 1,050.00","EUR 2,100.00",EUR,1
                2024-06-10T13:30:00Z,NVDA,STOCK SPLIT,18,,EUR 0,EUR,1
                2024-07-01T08:00:00Z,,CUSTODY FEE,,,EUR -0.12,EUR,1
                """;

        ParseResult result = parseWithUsdRate(csv);

        assertEquals(1, result.getTransactions().size());
        Transaction buy = result.getTransactions().get(0);
        assertEquals(TransactionType.BUY, buy.getType());
        assertEquals(0, new BigDecimal("2100.00").compareTo(buy.getTotalEur()), "tisucice s zarezom");

        assertEquals(1, result.getSkippedRows().size(), "split mijenja poziciju - korisnik ga mora vidjeti");
        assertTrue(result.getSkippedRows().get(0).reason().contains("STOCK SPLIT"));
    }

    @Test
    void povijestTransakcijaDvijeIdenticneTransakcijeImajuRazliciteExternalIdeve() throws IOException {
        String csv = """
                Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
                2026-02-02T10:00:00Z,TSLA,BUY - MARKET,0.5,EUR 300.00,EUR 150.00,EUR,1
                2026-02-02T10:00:00Z,TSLA,BUY - MARKET,0.5,EUR 300.00,EUR 150.00,EUR,1
                """;

        List<Transaction> txs = parseWithUsdRate(csv).getTransactions();

        assertEquals(2, txs.size());
        assertNotEquals(txs.get(0).getExternalId(), txs.get(1).getExternalId());
    }

    @Test
    void taxReportDividendaCuvaPorezPoOdbitku() throws IOException {
        String csv = """
                Other income & fees
                Date,Symbol,Security name,ISIN,Country,Gross amount,Withholding tax,Net Amount,Currency
                2026-03-27,ORCL,Oracle dividend,US68389X1054,US,0.50,€0.15,€0.35,EUR
                2026-03-27,GRMN,Garmin dividend,CH0114405324,CH,0.01,$0,€0.01,EUR
                """;

        ParseResult result = parse(csv);

        assertEquals(RevolutCsvParser.SOURCE_TAX_REPORT, result.getSourceFormat());
        assertEquals(0, new BigDecimal("0.15").compareTo(result.getTransactions().get(0).getWithholdingTaxEur()));
        assertEquals(0, BigDecimal.ZERO.compareTo(result.getTransactions().get(1).getWithholdingTaxEur()));
        assertEquals(java.time.LocalDate.of(2026, 3, 27), result.getPeriodFrom());
    }

    @Test
    void taxReportPorezPoOdbitkuUDolarimaSeKonvertira() throws IOException {
        String csv = """
                Other income & fees
                Date,Symbol,Security name,ISIN,Country,Gross amount,Withholding tax,Net Amount,Currency
                2026-03-27,ORCL,Oracle dividend,US68389X1054,US,0.50,$0.116,€0.35,EUR
                """;

        Transaction tx = parseWithUsdRate(csv).getTransactions().get(0);

        assertEquals(0, new BigDecimal("0.1000").compareTo(tx.getWithholdingTaxEur()));
    }

    @Test
    void povijestBiljeziRazdobljeIFormatISplitNosiPodatkeZaRucniUnos() throws IOException {
        String csv = """
                Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate
                2026-01-05T09:00:00Z,,CASH TOP-UP,,,EUR 100,EUR,1.0
                2026-03-23T13:32:31.009Z,NVDA,STOCK SPLIT,9,,EUR 0,EUR,1.0
                2026-04-06T09:05:08Z,,CASH WITHDRAWAL,,,EUR -6.86,EUR,1.0
                """;

        ParseResult result = parse(csv);

        assertEquals(RevolutCsvParser.SOURCE_HISTORY, result.getSourceFormat());
        assertEquals(java.time.LocalDate.of(2026, 1, 5), result.getPeriodFrom());
        assertEquals(java.time.LocalDate.of(2026, 4, 6), result.getPeriodTo());
        assertEquals(1, result.getSkippedRows().size());
        ParseResult.CorporateActionHint hint = result.getSkippedRows().get(0).corporateAction();
        assertNotNull(hint);
        assertEquals("NVDA", hint.ticker());
        assertEquals(java.time.LocalDate.of(2026, 3, 23), hint.date());
    }
}
