package hr.porezno.taxapp.service;

import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.MatchedLot;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Uparuje BUY i SELL transakcije po ISIN-u metodom FIFO (First In, First Out) -
 * clanak 67. Zakona o porezu na dohodak: kod visestrukih kupnji iste imovine,
 * prilikom prodaje se prvo "trose" najstarije kupljene jedinice.
 *
 * Napomena o naknadama: pretpostavlja se da je "Total" iz izvora vec neto iznos
 * (ukljucuje naknade), sto odgovara uobicajenom Trading212 CSV izvozu. Ako se
 * koristi drugi izvor gdje to ne vrijedi, potrebno je prilagoditi izracun
 * costPerUnit/proceedsPerUnit.
 *
 * Grupiranje: standardno po BROKERU + ISIN-u (ili tickeru ako ISIN fali) -
 * FIFO NIKAD ne upari kupnju kod jednog brokera s prodajom kod drugog, cak i
 * za isti vrijednosni papir (svaki broker se promatra kao odvojeni "pool"
 * dionica za potrebe ovog obracuna - transferi papira izmedu brokera trenutno
 * nisu posebno prepoznati, vidi upozorenja u ReportController). Ako
 * transakcija ima postavljen "lotGroupKey" (vidi Transaction), taj kljuc ima
 * DODATNU prednost unutar istog brokera - koristi se za pred-uparene lotove
 * iz izvjestaja koji vec daju tocan par datum stjecanja/prodaje (npr. Revolut
 * Tax Report), da se sintetski BUY+SELL par jednog retka nikad ne pomijesa s
 * drugim redovima istog ISIN-a.
 *
 * SPLIT (rucni unos): sve jos otvorene kupnje tog papira dobivaju kolicinu
 * pomnozenu omjerom splitNew/splitOld, a nabavnu cijenu po komadu podijeljenu
 * istim omjerom - ukupni trosak i datum stjecanja (pravilo 2 godine) ostaju.
 *
 * Nakon uparivanja ostaju otvorene kupnje = trenutne pozicije (vidi
 * MatchResult.openPositions), osim za pred-uparene lotove (lotGroupKey).
 */
@Service
public class FifoMatchingService {

    /** Prodana kolicina za koju u povijesti nema dovoljno kupnji (nepotpuna povijest ili transfer izmedu brokera). */
    public record Shortfall(String pool, String instrument, BigDecimal quantity, LocalDateTime sellDate) {}

    /** Jos neprodani dio jedne kupnje (nakon eventualnih splitova). */
    public record OpenLotView(LocalDateTime buyDate, BigDecimal quantity, BigDecimal costPerUnitEur) {}

    /** Otvorena pozicija jednog papira u jednom poolu (broker ili CRYPTO), lotovi od najstarijeg. */
    public record OpenPosition(String pool, String instrument, BrokerType broker, String isin, String ticker,
                               String name, List<OpenLotView> lots) {}

    public record MatchResult(List<MatchedLot> lots, List<Shortfall> shortfalls, List<OpenPosition> openPositions) {}

    /**
     * Redoslijed unutar iste grupe: vrijeme, pa BUY prije SELL (isti trenutak),
     * pa redni broj retka i externalId - da rezultat NIJE ovisan o redoslijedu
     * kojim baza vrati retke s istim timestampom.
     */
    private static final Comparator<Transaction> ORDER = Comparator
            .comparing(Transaction::getDateTime)
            .thenComparing(FifoMatchingService::typeRank)
            .thenComparingInt(Transaction::getSourceRowIndex)
            .thenComparing(Transaction::getExternalId, Comparator.nullsFirst(Comparator.naturalOrder()));

    public List<MatchedLot> match(List<Transaction> transactions) {
        return matchWithDiagnostics(transactions).lots();
    }

    public MatchResult matchWithDiagnostics(List<Transaction> transactions) {
        List<MatchedLot> result = new ArrayList<>();
        List<Shortfall> shortfalls = new ArrayList<>();

        List<OpenPosition> openPositions = new ArrayList<>();

        Map<String, List<Transaction>> byGroup = new LinkedHashMap<>();
        for (Transaction tx : transactions) {
            if (tx.getType() != TransactionType.BUY && tx.getType() != TransactionType.SELL
                    && tx.getType() != TransactionType.SPLIT) {
                continue;
            }
            String key = poolOf(tx.getBroker()) + "|" + instrumentKey(tx);
            byGroup.computeIfAbsent(key, k -> new ArrayList<>()).add(tx);
        }

        for (Map.Entry<String, List<Transaction>> entry : byGroup.entrySet()) {
            String[] parts = entry.getKey().split("\\|", 2);
            Deque<OpenLot> remaining = new ArrayDeque<>();
            result.addAll(matchForInstrument(entry.getValue(), parts[0], parts[1], shortfalls, remaining));

            boolean prePaired = entry.getValue().get(0).getLotGroupKey() != null;
            List<OpenLotView> lots = remaining.stream()
                    .filter(l -> l.remainingQuantity.signum() > 0)
                    .map(l -> new OpenLotView(l.buyDate, l.remainingQuantity, l.costPerUnitEur))
                    .toList();
            if (!prePaired && !lots.isEmpty()) {
                openPositions.add(toOpenPosition(parts[0], parts[1], entry.getValue(), lots));
            }
        }

        result.sort(Comparator.comparing(MatchedLot::getSellDate));
        return new MatchResult(result, shortfalls, openPositions);
    }

    /**
     * Dionice/ETF-ovi: odvojen pool po brokeru. Kripto: JEDAN zajednicki pool
     * ("CRYPTO") neovisno o platformi - BTC kupljen na Strikeu pa prebacen na
     * cold wallet i ponovno poslan na Strike za prodaju je i dalje isti
     * "komad" imovine s istim nabavnim datumom/cijenom.
     */
    public static String poolOf(BrokerType broker) {
        return broker != null && broker.isCrypto() ? "CRYPTO" : String.valueOf(broker);
    }

    /** Kljuc papira unutar poola: lotGroupKey (pred-upareni lot), inace ISIN, inace ticker. */
    public static String instrumentKey(Transaction tx) {
        if (tx.getLotGroupKey() != null) return tx.getLotGroupKey();
        return tx.getIsin() != null ? tx.getIsin() : tx.getTicker();
    }

    private static int typeRank(Transaction tx) {
        // SPLIT u istom trenutku kao kupnja/prodaja vrijedi prije njih (kupnja tog trenutka je vec po novom omjeru).
        if (tx.getType() == TransactionType.SPLIT) return 0;
        return tx.getType() == TransactionType.BUY ? 1 : 2;
    }

    /** Ime/ticker iz najnovije transakcije (broker ih ponekad promijeni), ISIN iz prve koja ga ima. */
    private OpenPosition toOpenPosition(String pool, String instrument, List<Transaction> txs, List<OpenLotView> lots) {
        Transaction latest = txs.stream().filter(t -> t.getType() != TransactionType.SPLIT)
                .max(Comparator.comparing(Transaction::getDateTime)).orElse(txs.get(0));
        String isin = txs.stream().map(Transaction::getIsin).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        String name = latest.getName() != null ? latest.getName()
                : txs.stream().map(Transaction::getName).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        return new OpenPosition(pool, instrument, latest.getBroker(), isin, latest.getTicker(), name, lots);
    }

    private List<MatchedLot> matchForInstrument(List<Transaction> txs, String pool, String instrument,
                                                List<Shortfall> shortfalls, Deque<OpenLot> openLots) {
        List<MatchedLot> matches = new ArrayList<>();
        List<Transaction> sorted = txs.stream()
                .sorted(ORDER)
                .toList();

        for (Transaction tx : sorted) {
            if (tx.getType() == TransactionType.SPLIT) {
                BigDecimal newShares = tx.getSplitNew();
                BigDecimal oldShares = tx.getSplitOld();
                if (newShares == null || oldShares == null || newShares.signum() <= 0 || oldShares.signum() <= 0) continue;
                for (OpenLot lot : openLots) {
                    lot.remainingQuantity = lot.remainingQuantity.multiply(newShares).divide(oldShares, 8, RoundingMode.HALF_UP);
                    lot.costPerUnitEur = lot.costPerUnitEur.multiply(oldShares).divide(newShares, 8, RoundingMode.HALF_UP);
                }

            } else if (tx.getType() == TransactionType.BUY) {
                BigDecimal qty = nz(tx.getQuantity());
                if (qty.signum() <= 0) continue;
                BigDecimal totalCost = nz(tx.getTotalEur()).abs();
                BigDecimal costPerUnit = qty.signum() == 0
                        ? BigDecimal.ZERO
                        : totalCost.divide(qty, 8, RoundingMode.HALF_UP);
                openLots.addLast(new OpenLot(tx.getDateTime(), qty, costPerUnit));

            } else if (tx.getType() == TransactionType.SELL) {
                BigDecimal sellQtyRemaining = nz(tx.getQuantity());
                if (sellQtyRemaining.signum() <= 0) continue;
                BigDecimal totalProceeds = nz(tx.getTotalEur()).abs();
                BigDecimal proceedsPerUnit = sellQtyRemaining.signum() == 0
                        ? BigDecimal.ZERO
                        : totalProceeds.divide(sellQtyRemaining, 8, RoundingMode.HALF_UP);

                while (sellQtyRemaining.signum() > 0 && !openLots.isEmpty()) {
                    OpenLot lot = openLots.peekFirst();
                    BigDecimal matchedQty = sellQtyRemaining.min(lot.remainingQuantity);

                    BigDecimal costBasis = matchedQty.multiply(lot.costPerUnitEur).setScale(4, RoundingMode.HALF_UP);
                    BigDecimal proceeds = matchedQty.multiply(proceedsPerUnit).setScale(4, RoundingMode.HALF_UP);
                    BigDecimal gainLoss = proceeds.subtract(costBasis);

                    matches.add(MatchedLot.builder()
                            .isin(tx.getIsin())
                            .ticker(tx.getTicker())
                            .broker(tx.getBroker())
                            .buyDate(lot.buyDate)
                            .sellDate(tx.getDateTime())
                            .quantity(matchedQty)
                            .costBasisEur(costBasis)
                            .proceedsEur(proceeds)
                            .gainLossEur(gainLoss)
                            .sellExternalId(tx.getExternalId())
                            .build());

                    lot.remainingQuantity = lot.remainingQuantity.subtract(matchedQty);
                    sellQtyRemaining = sellQtyRemaining.subtract(matchedQty);

                    if (lot.remainingQuantity.signum() <= 0) {
                        openLots.pollFirst();
                    }
                }

                // Ostatak > 0: prodano je vise nego sto je evidentirano kupljeno u ovom
                // poolu (transfer iz drugog brokera ili nepotpuna povijest). Ne smije se
                // tiho ignorirati - vraca se kao Shortfall pa ga controller prikazuje.
                if (sellQtyRemaining.signum() > 0) {
                    shortfalls.add(new Shortfall(pool, instrument, sellQtyRemaining, tx.getDateTime()));
                }
            }
        }

        return matches;
    }

    private BigDecimal nz(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }
}
