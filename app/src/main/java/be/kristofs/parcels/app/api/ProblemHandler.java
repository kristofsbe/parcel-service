package be.kristofs.parcels.app.api;

import be.kristofs.parcels.app.api.dto.Dtos;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Renders every error as {@code application/problem+json} (RFC 9457) with the contract's problem
 * types. Framework errors keep their status (404 for unknown paths, 405, 415) and get the type
 * {@code not-found} or {@code bad-request}; anything unexpected is a 500 with {@code about:blank}.
 */
@RestControllerAdvice
class ProblemHandler {

  private static final Logger LOG = LoggerFactory.getLogger(ProblemHandler.class);

  @ExceptionHandler(ApiProblem.class)
  ResponseEntity<Dtos.Problem> problem(ApiProblem problem, HttpServletRequest request) {
    return ResponseEntity.status(problem.type().status())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(problem.body(request.getRequestURI()));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<Dtos.Problem> unreadable(
      HttpMessageNotReadableException e, HttpServletRequest request) {
    return problem(ApiProblem.badRequest("the request body is missing or unreadable"), request);
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Dtos.Problem> other(Exception e, HttpServletRequest request) {
    if (e instanceof ErrorResponse framework) {
      int status = framework.getStatusCode().value();
      ProblemType type = status == 404 ? ProblemType.NOT_FOUND : ProblemType.BAD_REQUEST;
      String detail = framework.getBody().getDetail();
      Dtos.Problem body =
          new Dtos.Problem(
              type.uri(),
              type.title(),
              status,
              detail == null ? e.getMessage() : detail,
              request.getRequestURI(),
              null,
              null,
              null);
      return ResponseEntity.status(status)
          .headers(framework.getHeaders())
          .contentType(MediaType.APPLICATION_PROBLEM_JSON)
          .body(body);
    }
    LOG.error("unexpected error on {} {}", request.getMethod(), request.getRequestURI(), e);
    HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new Dtos.Problem(
                "about:blank",
                status.getReasonPhrase(),
                status.value(),
                null,
                request.getRequestURI(),
                null,
                null,
                null));
  }
}
