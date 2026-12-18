package hr.porezno.taxapp.repository;

import hr.porezno.taxapp.model.UploadBatch;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UploadBatchRepository extends JpaRepository<UploadBatch, Long> {
}
