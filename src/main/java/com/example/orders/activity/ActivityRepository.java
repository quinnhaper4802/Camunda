package com.example.orders.activity;

import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ActivityRepository extends JpaRepository<ActivityEntity, Long> {

  @Modifying
  @Query("delete from ActivityEntity a where a.at < :before")
  int deleteOlderThan(@Param("before") Instant before);
}
