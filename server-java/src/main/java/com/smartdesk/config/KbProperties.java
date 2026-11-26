package com.smartdesk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 知识库本地存储与上传限制配置。
 */
@ConfigurationProperties(prefix = "smartdesk.kb")
public class KbProperties {

    private String storageDir = "../docs/kb";
    private long maxFileBytes = 1048576L;

    public String getStorageDir() {
        return storageDir;
    }

    public void setStorageDir(String storageDir) {
        this.storageDir = storageDir;
    }

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void setMaxFileBytes(long maxFileBytes) {
        this.maxFileBytes = maxFileBytes;
    }
}
