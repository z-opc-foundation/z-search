package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestControllerAdvice(basePackages = "com.zifang.z.search.web")
public class SearchExceptionHandler {

    @ExceptionHandler(SearchException.class)
    public ResponseEntity<Map<String, Object>> handleSearch(SearchException e) {
        return error(e.getStatus(), e.getType(), e.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception e) {
        String reason = e.getMessage() == null ? "invalid request" : e.getMessage();
        return error(400, "illegal_argument_exception", reason);
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String type, String reason) {
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("type", type);
        cause.put("reason", reason);
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("root_cause", List.of(cause));
        err.put("type", type);
        err.put("reason", reason);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", err);
        out.put("status", status);
        return ResponseEntity.status(HttpStatus.valueOf(status)).body(out);
    }
}
