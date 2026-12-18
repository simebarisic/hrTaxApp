package hr.porezno.taxapp.dto;

import hr.porezno.taxapp.model.BrokerType;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Jedan upload u povijesti uploadova.
 *
 * @param linkedCount    koliko spremljenih transakcija sadrzi ovaj upload (ukljucujuci one koje su i u drugim uploadovima)
 * @param exclusiveCount koliko ih je SAMO u ovom uploadu - toliko ce se obrisati ako se upload ponisti
 */
public record UploadBatchDto(
        Long id,
        BrokerType broker,
        String fileName,
        LocalDateTime uploadedAt,
        LocalDate periodFrom,
        LocalDate periodTo,
        String sourceFormat,
        int parsedCount,
        int importedCount,
        int skippedCount,
        int linkedCount,
        int exclusiveCount
) {}
