package com.familywishes.repository;

import com.familywishes.entity.LoginLocationEvent;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LoginLocationEventRepository extends JpaRepository<LoginLocationEvent, Long> {

  /**
   * Newest first. The user is fetched in the same query, so reading it does not cost one query per
   * row.
   */
  @Query(
      """
      SELECT e
      FROM LoginLocationEvent e
      JOIN FETCH e.user
      WHERE (:userIds IS NULL OR e.user.id IN (:userIds))
        AND e.loggedInAt >= COALESCE(:fromDate, e.loggedInAt)
        AND e.loggedInAt <= COALESCE(:toDate, e.loggedInAt)
      ORDER BY e.loggedInAt DESC
      """)
  List<LoginLocationEvent> findNewestWithUser(
      @Param("userIds") List<Long> userIds,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate,
      Pageable pageable);

  /** Every event in the range, used by the report export. */
  @Query(
      """
      SELECT e
      FROM LoginLocationEvent e
      JOIN FETCH e.user
      WHERE (:userIds IS NULL OR e.user.id IN (:userIds))
        AND e.loggedInAt >= COALESCE(:fromDate, e.loggedInAt)
        AND e.loggedInAt <= COALESCE(:toDate, e.loggedInAt)
        AND (:searchKey = ''
             OR LOWER(e.user.name) LIKE LOWER(CONCAT('%', :searchKey, '%'))
             OR LOWER(e.user.email) LIKE LOWER(CONCAT('%', :searchKey, '%'))
             OR LOWER(e.loginLocation) LIKE LOWER(CONCAT('%', :searchKey, '%'))
             OR LOWER(COALESCE(e.ipAddress, '')) LIKE LOWER(CONCAT('%', :searchKey, '%')))
      ORDER BY e.loggedInAt DESC
      """)
  List<LoginLocationEvent> findAllWithUser(
      @Param("userIds") List<Long> userIds,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate,
      @Param("searchKey") String searchKey);
}
