package hr.porezno.taxapp.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Rezultat simulirane prodaje. Porez se racuna kao RAZLIKA godisnjeg obracuna s i bez te prodaje,
 * pa uzima u obzir dobitke i gubitke koji su u toj godini vec ostvareni.
 *
 * @param exemptAllFrom datum od kojeg bi CIJELA ova prodaja bila neoporeziva (null ako vec jest)
 */
public record SimulationResultDto(
        LocalDate date,
        BigDecimal quantity,
        BigDecimal proceedsEur,
        BigDecimal costBasisEur,
        BigDecimal gainEur,
        BigDecimal taxableGainEur,
        BigDecimal exemptGainEur,
        YearTax yearBefore,
        YearTax yearAfter,
        BigDecimal taxIncreaseEur,
        BigDecimal netAfterTaxEur,
        LocalDate exemptAllFrom,
        List<Lot> lots
) {
    public record YearTax(int year, BigDecimal gainsEur, BigDecimal lossesEur, BigDecimal baseEur, BigDecimal taxEur) {}

    public record Lot(LocalDateTime buyDate, BigDecimal quantity, BigDecimal costBasisEur, BigDecimal proceedsEur,
                      BigDecimal gainEur, boolean exempt, LocalDate exemptFrom) {}
}
