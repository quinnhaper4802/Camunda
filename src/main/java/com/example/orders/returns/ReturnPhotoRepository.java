package com.example.orders.returns;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReturnPhotoRepository extends JpaRepository<ReturnPhotoEntity, String> {

  List<ReturnPhotoEntity> findByReturnIdOrderByUploadedAtAsc(String returnId);

  long countByReturnId(String returnId);

  Optional<ReturnPhotoEntity> findByPhotoIdAndReturnId(String photoId, String returnId);
}
