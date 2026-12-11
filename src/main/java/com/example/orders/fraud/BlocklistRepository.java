package com.example.orders.fraud;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BlocklistRepository extends JpaRepository<BlocklistEntryEntity, String> {

  List<BlocklistEntryEntity> findAllByOrderByCreatedAtDesc();

  List<BlocklistEntryEntity> findByValueIn(Collection<String> values);

  Optional<BlocklistEntryEntity> findByValue(String value);
}
