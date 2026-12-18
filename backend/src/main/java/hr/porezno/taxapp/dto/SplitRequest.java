package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Rucni unos splita: "newShares novih za oldShares starih" (npr. 10 za 1 = split 10:1,
 * 1 za 10 = obrnuti split). Papir se zadaje ISIN-om ili tickerom (bar jedno), isto kako
 * je spremljen u transakcijama tog brokera - inace ga FIFO nece povezati s kupnjama.
 */
public record SplitRequest(
        @NotNull BrokerType broker,
        String isin,
        String ticker,
        String name,
        @NotNull LocalDate date,
        @NotNull @Positive BigDecimal newShares,
        @NotNull @Positive BigDecimal oldShares
) {}
