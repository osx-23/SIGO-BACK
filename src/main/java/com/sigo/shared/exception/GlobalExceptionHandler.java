package com.sigo.shared.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.HttpRequestMethodNotSupportedException;

import java.time.OffsetDateTime;
import java.util.*;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

 @ExceptionHandler(ResourceNotFoundException.class)
 ResponseEntity<Map<String, Object>> nf(ResourceNotFoundException e) {
  return build(HttpStatus.NOT_FOUND, e.getMessage());
 }

 @ExceptionHandler({
         BusinessException.class,
         IllegalArgumentException.class
 })
 ResponseEntity<Map<String, Object>> bad(RuntimeException e) {
  return build(HttpStatus.BAD_REQUEST, e.getMessage());
 }

 @ExceptionHandler(ForbiddenException.class)
 ResponseEntity<Map<String, Object>> forbidden(ForbiddenException e) {
  return build(HttpStatus.FORBIDDEN, e.getMessage());
 }

 @ExceptionHandler(ConflictException.class)
 ResponseEntity<Map<String, Object>> conflict(ConflictException e) {
  return build(HttpStatus.CONFLICT, e.getMessage());
 }

 @ExceptionHandler(TooManyRequestsException.class)
 ResponseEntity<Map<String, Object>> tooMany(TooManyRequestsException e) {
  Map<String, Object> body = new LinkedHashMap<>();
  body.put("timestamp", OffsetDateTime.now());
  body.put("status", 429);
  body.put("error", HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase());
  body.put("message", e.getMessage());
  body.put("retryAfterSeconds", e.retryAfterSeconds());

  return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
          .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
          .body(body);
 }

 @ExceptionHandler(MethodArgumentNotValidException.class)
 ResponseEntity<Map<String, Object>> val(MethodArgumentNotValidException e) {

  Map<String, String> x = new LinkedHashMap<>();

  e.getBindingResult()
          .getFieldErrors()
          .forEach(f -> x.put(f.getField(), f.getDefaultMessage()));

  Map<String, Object> b = new LinkedHashMap<>();
  b.put("timestamp", OffsetDateTime.now());
  b.put("status", 400);
  b.put("message", "Hay datos inválidos");
  b.put("fields", x);

  return ResponseEntity.badRequest().body(b);
 }

 @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
 ResponseEntity<Map<String, Object>> status(
         org.springframework.web.server.ResponseStatusException e
 ) {
  HttpStatusCode status = e.getStatusCode();

  Map<String, Object> b = new LinkedHashMap<>();
  b.put("timestamp", OffsetDateTime.now());
  b.put("status", status.value());
  b.put("error", status.toString());
  b.put("message", e.getReason());

  if (status.is5xxServerError()) {
   log.error("ResponseStatusException no controlada. status={} reason={}", status.value(), e.getReason(), e);
  }

  return ResponseEntity.status(status).body(b);
 }

@ExceptionHandler(MethodArgumentTypeMismatchException.class)
ResponseEntity<Map<String, Object>> tipoInvalido(
        MethodArgumentTypeMismatchException e) {
    return build(
        HttpStatus.BAD_REQUEST,
        "El parámetro '" + e.getName() + "' tiene un formato inválido"
    );
}

@ExceptionHandler(MissingServletRequestParameterException.class)
ResponseEntity<Map<String, Object>> parametroFaltante(
        MissingServletRequestParameterException e) {
    return build(
        HttpStatus.BAD_REQUEST,
        "Falta un parámetro obligatorio: " + e.getParameterName()
    );
}

@ExceptionHandler(NoResourceFoundException.class)
ResponseEntity<Map<String, Object>> recursoNoEncontrado(
        NoResourceFoundException e) {
    return build(
        HttpStatus.NOT_FOUND,
        "Recurso no encontrado"
    );
}

@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
ResponseEntity<Map<String, Object>> metodoNoPermitido(
        HttpRequestMethodNotSupportedException e) {
    return ResponseEntity
        .status(HttpStatus.METHOD_NOT_ALLOWED)
        .headers(e.getHeaders())
        .body(build(
            HttpStatus.METHOD_NOT_ALLOWED,
            "Método HTTP no permitido"
        ).getBody());
}

 @ExceptionHandler(Exception.class)
 ResponseEntity<Map<String, Object>> gen(Exception e) {
  log.error("Error interno no controlado", e);
  return build(HttpStatus.INTERNAL_SERVER_ERROR, "Error interno del servidor");
 }

 private ResponseEntity<Map<String, Object>> build(HttpStatus s, String m) {
  Map<String, Object> b = new LinkedHashMap<>();
  b.put("timestamp", OffsetDateTime.now());
  b.put("status", s.value());
  b.put("error", s.getReasonPhrase());
  b.put("message", m);
  return ResponseEntity.status(s).body(b);
 }
}
