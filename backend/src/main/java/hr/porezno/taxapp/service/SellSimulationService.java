package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.SimulationRequest;
import hr.porezno.taxapp.dto.SimulationResultDto;
import hr.porezno.taxapp.model.MatchedLot;
import hr.porezno.taxapp.model.TaxYearSummary;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * "Koliko bih poreza platio da prodam X": cijela povijest + jedna zamisljena
 * prodaja ide kroz ISTI FIFO i porezni obracun kao stvarni podaci. Porez
 * prodaje je razlika godisnjeg poreza s tom prodajom i bez nje - tako se
 * automatski uracunaju dobici/gubici koji su te godine vec ostvareni.
 * Nista se ne sprema u bazu.
 */
@Service
public class SellSimulationService {

    static final String SIMULATION_ID = "SIMULATION";

    private final FifoMatchingService fifoMatchingService;
    private final TaxCalculationService taxCalculationService;

    public SellSimulationService(FifoMatchingService fifoMatchingService, TaxCalculationService taxCalculationService) {
        this.fifoMatchingService = fifoMatchingService;
        this.taxCalculationService = taxCalculationService;
    }

    public SimulationResultDto simulate(List<Transaction> stored, SimulationRequest req, LocalDate today) {
        LocalDate date = req.date() != null ? req.date() : today;
        if (date.isBefore(today)) {
            throw new IllegalArgumentException("Datum simulirane prodaje ne moze biti u proslosti.");
        }

        FifoMatchingService.MatchResult before = fifoMatchingService.matchWithDiagnostics(stored);
        String pool = FifoMatchingService.poolOf(req.broker());
        FifoMatchingService.OpenPosition position = before.openPositions().stream()
                .filter(p -> p.pool().equals(pool) && p.instrument().equals(req.instrument()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Nema otvorene pozicije " + req.instrument() + " kod " + pool + "."));
        BigDecimal open = position.lots().stream().map(FifoMatchingService.OpenLotView::quantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (req.quantity().compareTo(open) > 0) {
            throw new IllegalArgumentException("Mozes prodati najvise " + open.stripTrailingZeros().toPlainString()
                    + " (toliko je otvoreno u poziciji).");
        }

        // Zamisljena prodaja mora upasti u istu FIFO grupu: ISIN ako je pozicija grupirana po ISIN-u, inace ticker.
        boolean byIsin = req.instrument().equals(position.isin());
        Transaction sale = Transaction.builder()
                .externalId(SIMULATION_ID)
                .broker(position.broker())
                .dateTime(date.atTime(23, 59, 59))
                .type(TransactionType.SELL)
                .isin(byIsin ? position.isin() : null)
                .ticker(byIsin ? position.ticker() : req.instrument())
                .name(position.name())
                .quantity(req.quantity())
                .pricePerShare(req.pricePerUnitEur())
                .currency("EUR")
                .exchangeRateToEur(BigDecimal.ONE)
                .feesEur(BigDecimal.ZERO)
                .totalEur(req.quantity().multiply(req.pricePerUnitEur()).setScale(4, RoundingMode.HALF_UP))
                .build();

        List<Transaction> withSale = new ArrayList<>(stored);
        withSale.add(sale);
        List<MatchedLot> afterLots = fifoMatchingService.match(withSale);

        int year = date.getYear();
        SimulationResultDto.YearTax yearBefore = yearTax(taxCalculationService.calculate(before.lots()), year);
        SimulationResultDto.YearTax yearAfter = yearTax(taxCalculationService.calculate(afterLots), year);

        List<SimulationResultDto.Lot> lots = new ArrayList<>();
        BigDecimal proceeds = BigDecimal.ZERO, cost = BigDecimal.ZERO, taxable = BigDecimal.ZERO, exempt = BigDecimal.ZERO;
        LocalDate exemptAllFrom = null;
        for (MatchedLot lot : afterLots) {
            if (!SIMULATION_ID.equals(lot.getSellExternalId())) continue;
            boolean isExempt = lot.isExemptOverTwoYears();
            LocalDate exemptFrom = MatchedLot.exemptFrom(lot.getBuyDate());
            lots.add(new SimulationResultDto.Lot(lot.getBuyDate(), lot.getQuantity(), lot.getCostBasisEur(),
                    lot.getProceedsEur(), lot.getGainLossEur(), isExempt, exemptFrom));
            proceeds = proceeds.add(lot.getProceedsEur());
            cost = cost.add(lot.getCostBasisEur());
            if (isExempt) {
                exempt = exempt.add(lot.getGainLossEur());
            } else {
                taxable = taxable.add(lot.getGainLossEur());
                if (exemptAllFrom == null || exemptFrom.isAfter(exemptAllFrom)) exemptAllFrom = exemptFrom;
            }
        }

        BigDecimal taxIncrease = yearAfter.taxEur().subtract(yearBefore.taxEur());
        return new SimulationResultDto(date, req.quantity(), money(proceeds), money(cost), money(proceeds.subtract(cost)),
                money(taxable), money(exempt), yearBefore, yearAfter, taxIncrease,
                money(proceeds).subtract(taxIncrease), exemptAllFrom, lots);
    }

    private SimulationResultDto.YearTax yearTax(List<TaxYearSummary> summaries, int year) {
        return summaries.stream()
                .filter(s -> s.getYear() == year)
                .findFirst()
                .map(s -> new SimulationResultDto.YearTax(year, s.getTotalTaxableGainsEur(), s.getTotalTaxableLossesEur(),
                        s.getNetTaxableBaseEur(), s.getTaxDueEur()))
                .orElse(new SimulationResultDto.YearTax(year, money(BigDecimal.ZERO), money(BigDecimal.ZERO),
                        money(BigDecimal.ZERO), money(BigDecimal.ZERO)));
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
