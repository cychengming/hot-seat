package com.hotseat;

import com.hotseat.config.HotSeatProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(HotSeatProperties.class)
public class HotSeatApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(HotSeatApiApplication.class, args);
    }
}
