// SPDX-License-Identifier: MIT
package com.steadtrack;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * SteadTrack 项目管理服务入口。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class SteadTrackApplication {

    public static void main(String[] args) {
        SpringApplication.run(SteadTrackApplication.class, args);
    }
}