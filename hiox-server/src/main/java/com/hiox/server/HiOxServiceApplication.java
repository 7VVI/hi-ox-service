package com.hiox.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 海鸥测绘 AI 客服服务端。Spring 仅承担 Web/IoC 职责，AI 能力全部来自自研 harness。 */
@SpringBootApplication
@EnableScheduling
public class HiOxServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(HiOxServiceApplication.class, args);
    }
}
