package com.example.sandbox.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.sandbox.agent.ChatStoppedException;
import com.example.sandbox.agent.SessionBusyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException ex) {
        return build(HttpStatus.BAD_REQUEST, "请求参数错误", ex);
    }

    @ExceptionHandler(ChatStoppedException.class)
    public ResponseEntity<Map<String, Object>> stopped(ChatStoppedException ex) {
        return build(HttpStatus.CONFLICT, "对话已停止", ex);
    }

    @ExceptionHandler(SessionBusyException.class)
    public ResponseEntity<Map<String, Object>> busy(SessionBusyException ex) {
        return build(HttpStatus.CONFLICT, "会话正在执行另一条消息", ex);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> serverError(Exception ex) {
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "服务执行失败", ex);
    }

    private ResponseEntity<Map<String, Object>> build(HttpStatus status, String message, Exception ex) {
        log.warn("{}: {}", message, ex.getMessage(), ex);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("detail", rootMessage(ex));
        body.put("status", status.value());
        return ResponseEntity.status(status).body(body);
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
