package com.example.ticket.sales.adapter.web;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ticket.sales.domain.AdmissionRequiredException;
import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.OrderNotPendingException;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.PaymentUnavailableException;
import com.example.ticket.sales.domain.PendingOrderExistsException;

/**
 * The error table of every sales HTTP controller, sanitized ProblemDetails (S6, S8). Consulted before
 * DatabaseUnavailable; an outage matches nothing here and reaches it (503).
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class WebErrors {

	@ExceptionHandler(NotFoundException.class)
	ProblemDetail notFound(NotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler({ MethodArgumentNotValidException.class, HttpMessageNotReadableException.class })
	ProblemDetail badRequest() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request");
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ProblemDetail typeMismatch() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request parameter");
	}

	@ExceptionHandler(OrderNotPendingException.class)
	ProblemDetail notPending(OrderNotPendingException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler(PaymentUnavailableException.class)
	ProblemDetail paymentUnavailable(PaymentUnavailableException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
	}

	@ExceptionHandler(OrderRejectedException.class)
	ProblemDetail rejected(OrderRejectedException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

	@ExceptionHandler(AdmissionRequiredException.class)
	ProblemDetail admissionRequired(AdmissionRequiredException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.getMessage());
	}

	@ExceptionHandler(PendingOrderExistsException.class)
	ProblemDetail pendingOrderExists(PendingOrderExistsException e) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
		problem.setProperty("orderId", e.orderId());
		return problem;
	}

	/** A lock held past lock_timeout (200 ms, #23) is contention: it fails fast like a claimed Seat. */
	@ExceptionHandler(CannotAcquireLockException.class)
	ProblemDetail busy() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "busy, try again");
	}
}
