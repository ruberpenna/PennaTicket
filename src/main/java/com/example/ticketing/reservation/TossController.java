package com.example.ticketing.reservation;

import com.example.ticketing.auth.CurrentMemberId;
import com.example.ticketing.payment.TossPayments;
import com.example.ticketing.reservation.ReservationDtos.PaymentResponse;
import com.example.ticketing.reservation.ReservationDtos.PaymentTarget;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reservations")
public class TossController {

	private final ReservationService reservations;
	private final ReservationPaymentService payments;
	private final TossPayments toss;

	public TossController(ReservationService reservations, ReservationPaymentService payments, TossPayments toss) {
		this.reservations = reservations;
		this.payments = payments;
		this.toss = toss;
	}

	public record Config(boolean enabled, String clientKey) {
	}

	public record Confirmation(@NotBlank @Size(max = 200) String paymentKey, @NotBlank String orderId,
			@Positive long amount) {
	}

	@GetMapping("/payment-config")
	Config config() {
		return new Config(toss.enabled(), toss.clientKey());
	}

	@PostMapping("/{id}/toss/checkout")
	PaymentTarget checkout(@PathVariable Long id, @CurrentMemberId Long member) {
		return reservations.checkout(id, member);
	}

	@PostMapping("/{id}/toss/confirm")
	PaymentResponse confirm(@PathVariable Long id, @CurrentMemberId Long member,
			@Valid @RequestBody Confirmation request) {
		return payments.confirmToss(id, member, request.orderId(), request.amount(), request.paymentKey());
	}
}
