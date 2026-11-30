package com.membershipflow.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void missingPath_answersNotFoundWithoutErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response =
                handler.handle(new NoResourceFoundException(HttpMethod.GET, "api/v1/courses/"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().code()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(output.getOut()).doesNotContain("ERROR");
    }

    @Test
    void unsupportedMethod_answersMethodNotAllowedWithoutErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response =
                handler.handle(new HttpRequestMethodNotSupportedException("DELETE"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getBody().code()).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(output.getOut()).doesNotContain("ERROR");
    }

    @Test
    void missingParameter_answersBadRequestWithoutErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response =
                handler.handle(new MissingServletRequestParameterException("planId", "Long"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(output.getOut()).doesNotContain("ERROR");
    }

    @Test
    void unreadableBody_answersBadRequestWithoutErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response = handler.handle(
                new HttpMessageNotReadableException("JSON parse error", new MockHttpInputMessage(new byte[0])));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(output.getOut()).doesNotContain("ERROR");
    }

    @Test
    void clientDisconnect_isNotReportedAsError(CapturedOutput output) {
        handler.handleClientAbort(new AsyncRequestNotUsableException(
                "ServletOutputStream failed to flush: java.io.IOException: Broken pipe"));

        assertThat(output.getOut()).doesNotContain("ERROR");
    }

    @Test
    void serverSideStatusException_staysInternalErrorWithErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response =
                handler.handle(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(output.getOut()).contains("ERROR").contains("Unhandled exception");
    }

    @Test
    void unexpectedException_staysInternalErrorWithErrorLog(CapturedOutput output) {
        ResponseEntity<ErrorResponse> response = handler.handle(new IllegalStateException("boom"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(output.getOut()).contains("ERROR").contains("Unhandled exception");
    }
}
