package com.example.ticketing.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 결과를 모르는 결제가 있는지 주기적으로 확인한다. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "ticketing.reservation.payment-reconciliation.enabled", matchIfMissing = true)
class PaymentReconciliationScheduler {

	private final PaymentReconciler paymentReconciler;

	PaymentReconciliationScheduler(PaymentReconciler paymentReconciler) {
		this.paymentReconciler = paymentReconciler;
	}

	@Scheduled(fixedDelayString = "${ticketing.reservation.payment-reconciliation.interval:30s}")
	void reconcile() {
		paymentReconciler.reconcile();
	}

}
