package hr.porezno.taxapp.service;

import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Revolut ima dva exporta koji opisuju ISTE prodaje i dividende na razlicit nacin:
 * Tax Report (pred-upareni lotovi, "REVOLUT:SELL:REV-LOT...", "REVOLUT:DIV:...") i
 * povijest transakcija ("REVOLUT:TX:..."). Imaju razlicite externalId-eve pa ih
 * deduplikacija ne prepoznaje - ista prodaja bi se brojala dvaput.
 *
 * Detektor trazi prodaje/dividende istog tickera u OBA formata s datumom unutar
 * 1 dana (Tax Report ima samo datum, povijest UTC vrijeme pretvoreno u lokalno).
 */
@Component
public class RevolutOverlapDetector {

    static final String HISTORY = "povijest transakcija";
    static final String TAX_REPORT = "Tax Report";

    private static final DateTimeFormatter HR_DATE = DateTimeFormatter.ofPattern("d. M. yyyy.");

    public record Overlap(String ticker, TransactionType type, LocalDate taxReportDate, LocalDate historyDate) {
        public String describe() {
            return ticker + " " + (type == TransactionType.SELL ? "prodaja" : "dividenda") + " " + taxReportDate.format(HR_DATE);
        }
    }

    /** Format Revolut transakcije po externalId-u; null za ostale brokere i rucne unose. */
    static String formatOf(Transaction tx) {
        if (tx.getBroker() != BrokerType.REVOLUT || tx.getExternalId() == null) return null;
        String id = tx.getExternalId();
        if (id.startsWith("REVOLUT:TX:")) return HISTORY;
        if (id.startsWith("REVOLUT:SELL:") || id.startsWith("REVOLUT:BUY:") || id.startsWith("REVOLUT:DIV:")) return TAX_REPORT;
        return null;
    }

    /**
     * Prodaje/dividende iz {@code candidates} koje vec postoje u DRUGOM Revolut formatu u {@code existing}.
     * Za provjeru vec spremljenih podataka pozovi s istom kolekcijom za oba argumenta.
     */
    public List<Overlap> find(Collection<Transaction> candidates, Collection<Transaction> existing) {
        Map<String, List<LocalDate>> index = new HashMap<>();
        for (Transaction tx : existing) {
            String key = key(tx);
            if (key != null) index.computeIfAbsent(key, k -> new ArrayList<>()).add(tx.getDateTime().toLocalDate());
        }

        Set<Overlap> found = new LinkedHashSet<>();
        for (Transaction tx : candidates) {
            String format = formatOf(tx);
            if (key(tx) == null) continue;
            String otherFormat = HISTORY.equals(format) ? TAX_REPORT : HISTORY;
            String otherKey = otherFormat + "|" + tx.getType() + "|" + tx.getTicker().toUpperCase(Locale.ROOT);
            LocalDate date = tx.getDateTime().toLocalDate();
            for (LocalDate other : index.getOrDefault(otherKey, List.of())) {
                if (Math.abs(ChronoUnit.DAYS.between(date, other)) <= 1) {
                    LocalDate taxReportDate = TAX_REPORT.equals(format) ? date : other;
                    LocalDate historyDate = HISTORY.equals(format) ? date : other;
                    found.add(new Overlap(tx.getTicker().toUpperCase(Locale.ROOT), tx.getType(), taxReportDate, historyDate));
                }
            }
        }
        List<Overlap> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparing(Overlap::taxReportDate).thenComparing(Overlap::ticker));
        return sorted;
    }

    private static String key(Transaction tx) {
        String format = formatOf(tx);
        if (format == null || tx.getTicker() == null || tx.getDateTime() == null) return null;
        if (tx.getType() != TransactionType.SELL && tx.getType() != TransactionType.DIVIDEND) return null;
        return format + "|" + tx.getType() + "|" + tx.getTicker().toUpperCase(Locale.ROOT);
    }

    /** Kratak opis za poruku: prvih nekoliko preklapanja + koliko ih je jos. */
    public static String summarize(List<Overlap> overlaps) {
        int shown = Math.min(5, overlaps.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(overlaps.get(i).describe());
        }
        if (overlaps.size() > shown) sb.append(" i jos ").append(overlaps.size() - shown);
        return sb.toString();
    }
}
