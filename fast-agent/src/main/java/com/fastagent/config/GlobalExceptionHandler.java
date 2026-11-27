package com.fastagent.config;

import com.fastagent.util.AppLog;
import com.fastagent.util.ApiException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一异常出口。
 *
 * <p>关键点：受理阶段的校验失败（未配 Key、消息为空）必须在后台推理启动之前
 * 以 400 + JSON 返回，前端才能 catch 到可读原因；否则前端只能拿到一个
 * 看似成功的 threadId，表现为「发送后没有任何反应」。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException e) {
        AppLog.warn("业务校验失败(%d): %s", e.getStatus(), e.getMessage());
        return build(e.getStatus(), e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception e) {
        // 原始异常只进日志（带堆栈）；给前端的必须是一句人话，
        // 否则界面上会直接铺出 SaTokenContextException / SQL 片段这类东西
        AppLog.error(e, "接口异常");
        return build(500, "服务内部错误，请稍后重试（详细原因见日志）");
    }

    private static ResponseEntity<Map<String, Object>> build(int status, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("message", message);
        return ResponseEntity.status(status).body(m);
    }
}
