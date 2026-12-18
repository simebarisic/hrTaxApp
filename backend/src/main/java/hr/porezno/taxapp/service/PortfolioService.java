package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.OpenPositionDto;
import hr.porezno.taxapp.model.MatchedLot;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Otvorene pozicije (jos neprodane kupnje iz FIFO-a) s datumom od kojeg je
 * prodaja svakog dijela neoporeziva (pravilo 2 godine, isto kao u obracunu).
 *
 * Usporedba ovih kolicina sa stanjem u aplikaciji brokera je ujedno provjera
 * potpunosti: ako se ne poklapaju, neki export (ili split) nedostaje.
 */
@Service
public class PortfolioService {

    public List<OpenPositionDto> build(List<FifoMatchingService.OpenPosition> positions, List<Transaction> transactions,
                                       LocalDate today) {
        Map<String, List<Transaction>> byKey = new HashMap<>();
        for (Transaction tx : transactions) {
            if (tx.getType() != TransactionType.BUY && tx.getType() != TransactionType.SELL
                    && tx.getType() != TransactionType.SPLIT) continue;
            if (tx.getLotGroupKey() != null) continue;
            byKey.computeIfAbsent(FifoMatchingService.poolOf(tx.getBroker()) + "|" + FifoMatchingService.instrumentKey(tx),
                    k -> new ArrayList<>()).add(tx);
        }

        List<OpenPositionDto> result = new ArrayList<>();
        for (FifoMatchingService.OpenPosition p : positions) {
            List<OpenPositionDto.Lot> lots = new ArrayList<>();
            BigDecimal quantity = BigDecimal.ZERO, cost = BigDecimal.ZERO, exemptQty = BigDecimal.ZERO;
            LocalDate nextExempt = null;
            for (FifoMatchingService.OpenLotView l : p.lots()) {
                LocalDate exemptFrom = MatchedLot.exemptFrom(l.buyDate());
                boolean exemptNow = !today.isBefore(exemptFrom);
                BigDecimal lotCost = l.quantity().multiply(l.costPerUnitEur()).setScale(2, RoundingMode.HALF_UP);
                lots.add(new OpenPositionDto.Lot(l.buyDate(), l.quantity(), l.costPerUnitEur(), lotCost, exemptFrom, exemptNow));
                quantity = quantity.add(l.quantity());
                cost = cost.add(l.quantity().multiply(l.costPerUnitEur()));
                if (exemptNow) {
                    exemptQty = exemptQty.add(l.quantity());
                } else if (nextExempt == null || exemptFrom.isBefore(nextExempt)) {
                    nextExempt = exemptFrom;
                }
            }
            BigDecimal nextExemptQty = BigDecimal.ZERO;
            if (nextExempt != null) {
                for (OpenPositionDto.Lot l : lots) {
                    if (l.exemptFrom().equals(nextExempt)) nextExemptQty = nextExemptQty.add(l.quantity());
                }
            }

            LastPrice last = lastKnownPrice(byKey.getOrDefault(p.pool() + "|" + p.instrument(), List.of()));
            LocalDate firstBuy = p.lots().stream().map(l -> l.buyDate().toLocalDate()).min(Comparator.naturalOrder()).orElse(null);

            result.add(new OpenPositionDto(p.pool(), p.instrument(), p.broker(), p.isin(), p.ticker(), p.name(),
                    quantity.stripTrailingZeros(),
                    cost.setScale(2, RoundingMode.HALF_UP),
                    quantity.signum() == 0 ? BigDecimal.ZERO : cost.divide(quantity, 4, RoundingMode.HALF_UP),
                    firstBuy,
                    exemptQty.stripTrailingZeros(),
                    nextExempt,
                    nextExemptQty.stripTrailingZeros(),
                    last == null ? null : last.price(),
                    last == null ? null : last.date(),
                    lots));
        }
        result.sort(Comparator.comparing((OpenPositionDto d) -> String.valueOf(d.broker()))
                .thenComparing(d -> d.ticker() == null ? "" : d.ticker()));
        return result;
    }

    private record LastPrice(BigDecimal price, LocalDate date) {}

    /** Cijena po komadu iz zadnje kupnje/prodaje (Total / kolicina), preracunata za kasnije splitove. */
    private LastPrice lastKnownPrice(List<Transaction> txs) {
        Transaction last = txs.stream()
                .filter(t -> t.getType() != TransactionType.SPLIT)
                .filter(t -> t.getQuantity() != null && t.getQuantity().signum() > 0 && t.getTotalEur() != null)
                .max(Comparator.comparing(Transaction::getDateTime))
                .orElse(null);
        if (last == null) return null;
        BigDecimal price = last.getTotalEur().abs().divide(last.getQuantity(), 8, RoundingMode.HALF_UP);
        for (Transaction t : txs) {
            if (t.getType() == TransactionType.SPLIT && t.getDateTime().isAfter(last.getDateTime())
                    && t.getSplitNew() != null && t.getSplitOld() != null && t.getSplitNew().signum() > 0) {
                price = price.multiply(t.getSplitOld()).divide(t.getSplitNew(), 8, RoundingMode.HALF_UP);
            }
        }
        return new LastPrice(price.setScale(4, RoundingMode.HALF_UP), last.getDateTime().toLocalDate());
    }
}
