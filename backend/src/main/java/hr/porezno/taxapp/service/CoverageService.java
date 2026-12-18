package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.BrokerCoverageDto;
import hr.porezno.taxapp.dto.BrokerCoverageDto.Period;
import hr.porezno.taxapp.dto.UploadBatchDto;
import hr.porezno.taxapp.model.BrokerType;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Iz razdoblja svih uploadova slaze pregled pokrivenosti po brokeru: koja su
 * razdoblja neprekinuto ucitana i gdje su praznine. Koristi se za prikaz i za
 * objasnjenje upozorenja "nema evidentirane kupnje" (koji export nedostaje).
 */
@Service
public class CoverageService {

    private static final DateTimeFormatter HR_DATE = DateTimeFormatter.ofPattern("d. M. yyyy.");

    public List<BrokerCoverageDto> build(List<UploadBatchDto> uploads) {
        Map<BrokerType, List<UploadBatchDto>> byBroker = new EnumMap<>(BrokerType.class);
        for (UploadBatchDto u : uploads) {
            if (u.periodFrom() == null || u.periodTo() == null || u.linkedCount() == 0) continue;
            byBroker.computeIfAbsent(u.broker(), b -> new ArrayList<>()).add(u);
        }

        List<BrokerCoverageDto> result = new ArrayList<>();
        for (Map.Entry<BrokerType, List<UploadBatchDto>> e : byBroker.entrySet()) {
            List<Period> raw = e.getValue().stream()
                    .map(u -> new Period(u.periodFrom(), u.periodTo()))
                    .sorted(Comparator.comparing(Period::from))
                    .toList();
            List<Period> merged = merge(raw);
            List<Period> gaps = new ArrayList<>();
            for (int i = 1; i < merged.size(); i++) {
                gaps.add(new Period(merged.get(i - 1).to().plusDays(1), merged.get(i).from().minusDays(1)));
            }
            result.add(new BrokerCoverageDto(e.getKey(), merged.get(0).from(), merged.get(merged.size() - 1).to(),
                    merged, gaps, e.getValue().size()));
        }
        return result;
    }

    /** Spaja razdoblja koja se preklapaju ili se nastavljaju jedno na drugo (bez praznog dana izmedu). */
    static List<Period> merge(List<Period> sorted) {
        List<Period> merged = new ArrayList<>();
        for (Period p : sorted) {
            if (!merged.isEmpty() && !p.from().isAfter(merged.get(merged.size() - 1).to().plusDays(1))) {
                Period last = merged.remove(merged.size() - 1);
                merged.add(new Period(last.from(), p.to().isAfter(last.to()) ? p.to() : last.to()));
            } else {
                merged.add(p);
            }
        }
        return merged;
    }

    /**
     * Objasnjenje za prodaju bez kupnje: koje razdoblje treba dodatno uploadati.
     * Vraca prazan string ako za brokera nema evidentiranih uploadova.
     */
    public String shortfallHint(BrokerCoverageDto coverage, LocalDate sellDate) {
        if (coverage == null) return "";
        Period containing = coverage.periods().stream()
                .filter(p -> !sellDate.isBefore(p.from()) && !sellDate.isAfter(p.to()))
                .findFirst().orElse(null);
        if (containing == null) {
            return " Datum prodaje nije u nijednom ucitanom razdoblju za " + coverage.broker()
                    + " - provjeri je li export za to razdoblje ucitan.";
        }
        int idx = coverage.periods().indexOf(containing);
        if (idx == 0) {
            return " Ucitani podaci za " + coverage.broker() + " pocinju " + fmt(containing.from())
                    + " - kupnja je vjerojatno prije toga: uploadaj export za razdoblje prije " + fmt(containing.from())
                    + " (najbolje od prve kupnje).";
        }
        Period gap = coverage.gaps().get(idx - 1);
        return " Za " + coverage.broker() + " nema ucitanih podataka od " + fmt(gap.from()) + " do " + fmt(gap.to())
                + " - kupnja je vjerojatno u toj praznini (ili jos ranije): uploadaj export za to razdoblje.";
    }

    private static String fmt(LocalDate d) {
        return d.format(HR_DATE);
    }
}
