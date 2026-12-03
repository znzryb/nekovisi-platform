package com.contesthelper;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * ContestHelper 后端入口。
 * 对应原 Python FastAPI 应用 (app/main.py)。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ContestHelperApplication {

    public static void main(String[] args) {
        SpringApplication.run(ContestHelperApplication.class, args);
    }
}
