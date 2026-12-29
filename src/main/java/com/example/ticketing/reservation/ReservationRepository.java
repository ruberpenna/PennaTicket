package com.example.ticketing.reservation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

/**
 * 예전 DAO + mapper.xml 역할. 구현 클래스는 Spring Data JPA가 실행 시점에 만들어 준다.
 * 기본 제공: findById, findAll, save, deleteById, count ...
 */
public interface ReservationRepository extends JpaRepository<Reservation, Long> {

	/**
	 * 메서드 이름 쿼리: select ... from reservation where member_id = ? order by id desc
	 * 연관된 좌석/공연은 지연 로딩이라, 꺼내 쓰면 예매 건수만큼 쿼리가 더 나간다(N+1). 비교 실습용.
	 */
	List<Reservation> findByMemberIdOrderByIdDesc(Long memberId);

	/** select count(*) from reservation where seat_id = ? (연관 엔티티의 id로도 메서드 이름 쿼리가 된다) */
	long countBySeatId(Long seatId);

	/**
	 * 상태를 바꾸기 전에 예매 행을 잠근다. 결제 확정과 취소(사용자/자동)가 겹쳐도 한쪽이 끝난 뒤의 상태를 보고 판단한다.
	 * 잠그지 않으면 둘 다 PENDING을 읽고 나중에 쓴 쪽이 이겨서, 결제된 예매의 좌석이 풀릴 수 있다.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select r from Reservation r where r.id = :id")
	Optional<Reservation> findByIdForUpdate(Long id);

	interface ExpiryCandidate {
		Long getId();

		LocalDateTime getReservedAt();
	}

	/** 처리할 때마다 대상이 줄어들므로 OFFSET 대신 직전 배치의 마지막 (예매 시각, id) 이후를 읽는다. */
	@Query("""
			select r.id as id, r.reservedAt as reservedAt from Reservation r
			 where r.status = com.example.ticketing.reservation.ReservationStatus.PENDING
			   and r.reservedAt < :cutoff
			   and r.paymentRequestedAt is null
			   and (:afterId = 0 or (r.reservedAt, r.id) > (:afterTime, :afterId))
			 order by r.reservedAt, r.id
			""")
	List<ExpiryCandidate> findOverdue(LocalDateTime cutoff, LocalDateTime afterTime, long afterId, Limit limit);

	/**
	 * 아직도 결제 대기면 잠그고 가져온다. 그 사이 결제/취소됐거나, 지금 누가 처리 중(SKIP LOCKED)이면 비어 있다.
	 * 앱이 여러 대여도 같은 예매를 두 번 취소하지 않는다.
	 */
	@Query(value = """
			select * from reservation
			 where id = :id
			   and status = 'PENDING'
			   and reserved_at < :cutoff
			   and payment_requested_at is null
			   for update skip locked
			""", nativeQuery = true)
	Optional<Reservation> lockOverdue(Long id, LocalDateTime cutoff);

	/** 결제를 요청한 지 한참 됐는데 결과를 모르는 예매 (취소된 예매도 포함: 돈이 빠져나갔으면 환불해야 한다) */
	@Query(value = """
			select id from reservation
			 where payment_requested_at < :cutoff
			   and coalesce(payment_retry_at, payment_requested_at) <= :now
			 order by coalesce(payment_retry_at, payment_requested_at), id
			 limit :batchSize
			""", nativeQuery = true)
	List<Long> findUnresolvedPaymentIds(LocalDateTime cutoff, LocalDateTime now, int batchSize);

	@Query(value = """
			select * from reservation
			 where id = :id and payment_requested_at < :cutoff
			   and coalesce(payment_retry_at, payment_requested_at) <= :now
			   for update skip locked
			""", nativeQuery = true)
	Optional<Reservation> lockDuePayment(Long id, LocalDateTime cutoff, LocalDateTime now);

	@Query("""
			select r.id from Reservation r
			 where r.refundRetryAt <= :now
			 order by r.refundRetryAt, r.id
			""")
	List<Long> findDueRefundIds(LocalDateTime now, Limit limit);

	@Query(value = """
			select * from reservation
			 where id = :id and status = 'REFUND_PENDING' and refund_retry_at <= :now
			   for update skip locked
			""", nativeQuery = true)
	Optional<Reservation> lockDueRefund(Long id, LocalDateTime now);

	/**
	 * JPQL + join fetch: 예매, 좌석, 공연을 조인 한 번으로 가져온다(N+1 해결).
	 * fetch join이 들어간 쿼리는 count 쿼리를 자동으로 못 만들어서 countQuery를 따로 적는다.
	 */
	@Query(value = """
			select r from Reservation r
			  join fetch r.seat s
			  join fetch s.performance p
			 where r.memberId = :memberId
			 order by r.reservedAt desc, r.id desc
			""",
			countQuery = "select count(r) from Reservation r where r.memberId = :memberId")
	Page<Reservation> findMyReservations(Long memberId, Pageable pageable);

	/**
	 * native SQL: 통계처럼 SQL을 직접 쓰는 게 나은 경우. 결과는 인터페이스 프로젝션으로 받는다
	 * (getter 이름 = 컬럼 별칭).
	 */
	@Query(value = """
			select s.grade      as grade,
			       count(*)     as soldCount,
			       sum(s.price) as amount
			  from reservation r
			  join seat s on s.id = r.seat_id
			 where s.performance_id = :performanceId
			   and r.status in ('CONFIRMED', 'REFUND_PENDING')
			 group by s.grade
			 order by amount desc
			""", nativeQuery = true)
	List<GradeSales> salesByGrade(Long performanceId);

	interface GradeSales {

		String getGrade();

		long getSoldCount();

		long getAmount();

	}

}
