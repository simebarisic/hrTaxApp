package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Trenutna (otvorena) pozicija jednog papira kod jednog brokera, izvedena iz FIFO-a.
 *
 * @param instrument          kljuc po kojem FIFO grupira (ISIN, ili ticker ako ISIN-a nema) - salje se natrag za simulaciju
 * @param exemptQuantity      koliko je komada danas vec drzano dulje od 2 godine (prodaja bi bila neoporeziva)
 * @param nextExemptDate      sljedeci datum kad neki komadi postaju neoporezivi (null ako su svi vec oslobodeni)
 * @param lastKnownPriceEur   cijena po komadu iz zadnje kupnje/prodaje tog papira (s naknadom) - samo orijentacijski
 */
public record OpenPositionDto(
        String pool,
        String instrument,
        BrokerType broker,
        String isin,
        String ticker,
        String name,
        BigDecimal quantity,
        BigDecimal costBasisEur,
        BigDecimal avgCostEur,
        LocalDate firstBuyDate,
        BigDecimal exemptQuantity,
        LocalDate nextExemptDate,
        BigDecimal nextExemptQuantity,
        BigDecimal lastKnownPriceEur,
        LocalDate lastKnownPriceDate,
        List<Lot> lots
) {
    public record Lot(LocalDateTime buyDate, BigDecimal quantity, BigDecimal costPerUnitEur, BigDecimal costBasisEur,
                      LocalDate exemptFrom, boolean exemptNow) {}
}
