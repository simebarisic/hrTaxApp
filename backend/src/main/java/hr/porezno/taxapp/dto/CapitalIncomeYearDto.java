package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Dohodak od kapitala koji NIJE kapitalna dobit (dividende i kamate) za jednu godinu.
 *
 * Dividenda: porez 12% na BRUTO iznos, umanjen za porez placen u inozemstvu (porez po odbitku),
 * najvise do iznosa hrvatskog poreza na tu dividendu. Kamate: 12% bez umanjenja.
 */
public record CapitalIncomeYearDto(
        int year,
        BigDecimal dividendsNetEur,
        BigDecimal withholdingEur,
        BigDecimal dividendsGrossEur,
        BigDecimal dividendTaxHrEur,
        BigDecimal foreignTaxCreditEur,
        BigDecimal dividendTaxDueEur,
        BigDecimal interestEur,
        BigDecimal interestTaxDueEur,
        BigDecimal totalTaxDueEur,
        List<DividendItem> dividends,
        Map<BrokerType, BigDecimal> interestByBroker,
        List<String> notes
) {
    /** @param withholdingKnown false ako izvor ne navodi porez po odbitku (uzet je kao 0) */
    public record DividendItem(LocalDate date, BrokerType broker, String ticker, String isin, String name,
                               BigDecimal netEur, BigDecimal withholdingEur, BigDecimal grossEur,
                               BigDecimal hrTaxEur, BigDecimal creditEur, BigDecimal dueEur, boolean withholdingKnown) {}
}
