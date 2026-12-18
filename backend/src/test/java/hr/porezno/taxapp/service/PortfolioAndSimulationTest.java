package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.OpenPositionDto;
import hr.porezno.taxapp.dto.SimulationRequest;
import hr.porezno.taxapp.dto.SimulationResultDto;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.MatchedLot;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Split u FIFO-u, otvorene pozicije (pravilo 2 godine) i simulacija prodaje. */
class PortfolioAndSimulationTest {

    private final FifoMatchingService fifo = new FifoMatchingService();
    private final PortfolioService portfolio = new PortfolioService();
    private final SellSimulationService simulation = new SellSimulationService(fifo, new TaxCalculationService());

    private static Transaction tx(String id, TransactionType type, String isin, LocalDateTime at, String qty, String total) {
        return Transaction.builder()
                .externalId(id).broker(BrokerType.TRADING212).type(type)
                .isin(isin).ticker("T-" + isin).name("Papir " + isin)
                .dateTime(at)
                .quantity(qty == null ? null : new BigDecimal(qty))
                .totalEur(total == null ? null : new BigDecimal(total))
                .currency("EUR").exchangeRateToEur(BigDecimal.ONE)
                .build();
    }

    private static Transaction split(String isin, LocalDate date, String newShares, String oldShares) {
        return Transaction.builder()
                .externalId("MANUAL:SPLIT:" + isin + date).broker(BrokerType.TRADING212).type(TransactionType.SPLIT)
                .isin(isin).ticker("T-" + isin).dateTime(date.atStartOfDay())
                .splitNew(new BigDecimal(newShares)).splitOld(new BigDecimal(oldShares))
                .build();
    }

    @Test
    void splitMnoziKolicinuADatumStjecanjaOstaje() {
        var buy = tx("b1", TransactionType.BUY, "US1", LocalDateTime.of(2023, 1, 10, 10, 0), "2", "200");
        var sp = split("US1", LocalDate.of(2024, 6, 10), "10", "1");
        var sell = tx("s1", TransactionType.SELL, "US1", LocalDateTime.of(2025, 3, 1, 10, 0), "20", "300");

        FifoMatchingService.MatchResult r = fifo.matchWithDiagnostics(List.of(buy, sp, sell));

        assertTrue(r.shortfalls().isEmpty(), "nakon splita 10:1 ima 20 komada - nema manjka");
        assertEquals(1, r.lots().size());
        MatchedLot lot = r.lots().get(0);
        assertEquals(0, new BigDecimal("200").compareTo(lot.getCostBasisEur()), "ukupni trosak ostaje 200");
        assertEquals(LocalDateTime.of(2023, 1, 10, 10, 0), lot.getBuyDate(), "datum stjecanja ostaje");
        assertTrue(lot.isExemptOverTwoYears());
        assertTrue(r.openPositions().isEmpty());
    }

    @Test
    void obrnutiSplitDijeliKolicinuIOstavljaOtvorenuPoziciju() {
        var buy = tx("b1", TransactionType.BUY, "US2", LocalDateTime.of(2026, 1, 10, 10, 0), "100", "50");
        var sp = split("US2", LocalDate.of(2026, 2, 1), "1", "10");

        FifoMatchingService.MatchResult r = fifo.matchWithDiagnostics(List.of(buy, sp));

        assertEquals(1, r.openPositions().size());
        FifoMatchingService.OpenLotView lot = r.openPositions().get(0).lots().get(0);
        assertEquals(0, new BigDecimal("10").compareTo(lot.quantity()));
        assertEquals(0, new BigDecimal("5").compareTo(lot.costPerUnitEur()));
    }

    @Test
    void otvorenePozicijeIDatumOslobodenja() {
        var b1 = tx("b1", TransactionType.BUY, "US3", LocalDateTime.of(2024, 3, 1, 10, 0), "1", "100");
        var b2 = tx("b2", TransactionType.BUY, "US3", LocalDateTime.of(2025, 9, 15, 10, 0), "2", "300");
        var s1 = tx("s1", TransactionType.SELL, "US3", LocalDateTime.of(2026, 1, 5, 10, 0), "0.5", "80");
        List<Transaction> all = List.of(b1, b2, s1);

        List<OpenPositionDto> positions = portfolio.build(fifo.matchWithDiagnostics(all).openPositions(), all,
                LocalDate.of(2026, 6, 1));

        assertEquals(1, positions.size());
        OpenPositionDto p = positions.get(0);
        assertEquals(0, new BigDecimal("2.5").compareTo(p.quantity()));
        assertEquals(0, new BigDecimal("350.00").compareTo(p.costBasisEur()), "0.5 x 100 + 2 x 150");
        assertEquals(0, new BigDecimal("0.5").compareTo(p.exemptQuantity()), "kupnja iz 2024. je oslobodena od 2. 3. 2026.");
        assertEquals(LocalDate.of(2027, 9, 16), p.nextExemptDate());
        assertEquals(0, new BigDecimal("2").compareTo(p.nextExemptQuantity()));
        assertEquals(0, new BigDecimal("160.0000").compareTo(p.lastKnownPriceEur()), "zadnja prodaja: 80 / 0.5");
        assertEquals(LocalDate.of(2024, 3, 1), p.firstBuyDate());
    }

    @Test
    void predUpareniLotoviNisuOtvorenePozicije() {
        var buy = Transaction.builder().externalId("REVOLUT:BUY:x").broker(BrokerType.REVOLUT).type(TransactionType.BUY)
                .ticker("TSLA").lotGroupKey("REV-LOT:x").dateTime(LocalDateTime.of(2025, 1, 1, 0, 0))
                .quantity(new BigDecimal("1.00000001")).totalEur(new BigDecimal("10")).build();
        var sell = Transaction.builder().externalId("REVOLUT:SELL:x").broker(BrokerType.REVOLUT).type(TransactionType.SELL)
                .ticker("TSLA").lotGroupKey("REV-LOT:x").dateTime(LocalDateTime.of(2025, 6, 1, 0, 0))
                .quantity(new BigDecimal("1")).totalEur(new BigDecimal("12")).build();

        assertTrue(fifo.matchWithDiagnostics(List.of(buy, sell)).openPositions().isEmpty());
    }

    @Test
    void simulacijaUzimaUObzirGubitkeIzIsteGodine() {
        var buyA = tx("bA", TransactionType.BUY, "A", LocalDateTime.of(2026, 1, 10, 10, 0), "10", "1000");
        var sellA = tx("sA", TransactionType.SELL, "A", LocalDateTime.of(2026, 2, 10, 10, 0), "10", "900");
        var buyB = tx("bB", TransactionType.BUY, "B", LocalDateTime.of(2026, 3, 1, 10, 0), "4", "400");
        List<Transaction> stored = List.of(buyA, sellA, buyB);

        // Dobit 150 na B, a u 2026. vec postoji gubitak 100 na A -> osnovica 50, porez 6.
        SimulationResultDto r = simulation.simulate(stored,
                new SimulationRequest(BrokerType.TRADING212, "B", new BigDecimal("2"), new BigDecimal("175"),
                        LocalDate.of(2026, 12, 20)),
                LocalDate.of(2026, 12, 18));

        assertEquals(0, new BigDecimal("350.00").compareTo(r.proceedsEur()));
        assertEquals(0, new BigDecimal("200.00").compareTo(r.costBasisEur()));
        assertEquals(0, new BigDecimal("150.00").compareTo(r.gainEur()));
        assertEquals(0, BigDecimal.ZERO.compareTo(r.yearBefore().taxEur()));
        assertEquals(0, new BigDecimal("50.00").compareTo(r.yearAfter().baseEur()));
        assertEquals(0, new BigDecimal("6.00").compareTo(r.taxIncreaseEur()));
        assertEquals(LocalDate.of(2028, 3, 2), r.exemptAllFrom());
        assertEquals(1, r.lots().size());
    }

    @Test
    void simulacijaNakonDvijeGodineJeNeoporeziva() {
        var buy = tx("b", TransactionType.BUY, "C", LocalDateTime.of(2024, 1, 10, 10, 0), "1", "100");

        SimulationResultDto r = simulation.simulate(List.of(buy),
                new SimulationRequest(BrokerType.TRADING212, "C", new BigDecimal("1"), new BigDecimal("500"), null),
                LocalDate.of(2026, 12, 18));

        assertEquals(0, new BigDecimal("400.00").compareTo(r.exemptGainEur()));
        assertEquals(0, BigDecimal.ZERO.compareTo(r.taxIncreaseEur()));
        assertNull(r.exemptAllFrom());
        assertEquals(LocalDate.of(2026, 12, 18), r.date(), "bez datuma = danas");
    }

    @Test
    void simulacijaOdbijaViseOdOtvoreneKolicineIProslost() {
        var buy = tx("b", TransactionType.BUY, "D", LocalDateTime.of(2026, 1, 10, 10, 0), "1", "100");
        LocalDate today = LocalDate.of(2026, 12, 18);

        assertThrows(IllegalArgumentException.class, () -> simulation.simulate(List.of(buy),
                new SimulationRequest(BrokerType.TRADING212, "D", new BigDecimal("2"), BigDecimal.TEN, null), today));
        assertThrows(IllegalArgumentException.class, () -> simulation.simulate(List.of(buy),
                new SimulationRequest(BrokerType.TRADING212, "D", BigDecimal.ONE, BigDecimal.TEN, today.minusDays(1)), today));
        assertThrows(IllegalArgumentException.class, () -> simulation.simulate(List.of(buy),
                new SimulationRequest(BrokerType.REVOLUT, "D", BigDecimal.ONE, BigDecimal.TEN, null), today));
    }

    @Test
    void simulacijaPoTickeruKadIsinNedostaje() {
        var buy = Transaction.builder().externalId("REVOLUT:TX:1").broker(BrokerType.REVOLUT).type(TransactionType.BUY)
                .ticker("MSTR").dateTime(LocalDateTime.of(2026, 1, 10, 10, 0))
                .quantity(new BigDecimal("2")).totalEur(new BigDecimal("400")).build();

        SimulationResultDto r = simulation.simulate(List.of(buy),
                new SimulationRequest(BrokerType.REVOLUT, "MSTR", BigDecimal.ONE, new BigDecimal("150"), null),
                LocalDate.of(2026, 12, 18));

        assertEquals(0, new BigDecimal("-50.00").compareTo(r.gainEur()));
        assertEquals(0, BigDecimal.ZERO.compareTo(r.taxIncreaseEur()));
    }
}
