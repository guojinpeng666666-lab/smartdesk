package com.smartdesk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Python AI 服务调用配置（超时时间可配置，默认 120s）。
 */
@ConfigurationProperties(prefix = "smartdesk.ai")
public class AiProperties {

    private String baseUrl = "http://127.0.0.1:8100";
    private long timeoutSeconds = 120L;
    private long connectTimeoutSeconds = 5L;

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public long getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(long timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public long getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public void setConnectTimeoutSeconds(long connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds;
    }
}
