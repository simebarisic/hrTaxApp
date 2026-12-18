package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.LocalDate;

/** "Sto ako prodam": kolicina papira (pozicija = broker + instrument) po cijeni po komadu u EUR, na datum (default danas). */
public record SimulationRequest(
        @NotNull BrokerType broker,
        @NotBlank String instrument,
        @NotNull @Positive BigDecimal quantity,
        @NotNull @Positive BigDecimal pricePerUnitEur,
        LocalDate date
) {}
