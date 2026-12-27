package com.nhnacademy.order_server.repository;

import com.nhnacademy.order_server.entity.CompensationTask;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CompensationTaskRepository extends JpaRepository<CompensationTask, Long> {

    List<CompensationTask> findTop50ByStatusAndNextAttemptAtLessThanEqualOrderById(
            CompensationTask.Status status, LocalDateTime now);

    boolean existsByOrderKeyAndType(String orderKey, CompensationTask.Type type);
}
