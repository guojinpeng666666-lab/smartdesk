package com.smartdesk;

import com.smartdesk.config.AiProperties;
import com.smartdesk.config.KbProperties;
import com.smartdesk.config.SlaProperties;
import com.smartdesk.security.JwtProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * SmartDesk Java 业务服务启动类。
 */
@SpringBootApplication
@EnableAsync
@EnableConfigurationProperties({ JwtProperties.class, KbProperties.class, AiProperties.class, SlaProperties.class })
public class SmartDeskApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartDeskApplication.class, args);
    }
}
