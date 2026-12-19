package com.appscrip.opsplatform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class OpsPlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(OpsPlatformApplication.class, args);
    }
}