package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;

import java.time.LocalDate;
import java.util.List;

/**
 * Koje je razdoblje ucitano za jednog brokera (unija razdoblja svih uploadova).
 *
 * @param periods neprekinuta ucitana razdoblja, kronoloski
 * @param gaps    razdoblja IZMEDU ucitanih, za koja nema podataka
 */
public record BrokerCoverageDto(
        BrokerType broker,
        LocalDate from,
        LocalDate to,
        List<Period> periods,
        List<Period> gaps,
        int uploadCount
) {
    public record Period(LocalDate from, LocalDate to) {}
}
