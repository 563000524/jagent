package com.fastagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fastagent.util.JsonFiles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot 4 的自动装配只提供 Jackson 3（tools.jackson）的 ObjectMapper，
 * 而本项目全部代码用的是 Jackson 2（com.fasterxml.jackson）的包。显式补一个
 * Jackson 2 的 bean，满足 @Autowired 注入（Jackson 3 的 bean 保留给框架自身）。
 */
@Configuration
public class Jackson2Config {

    @Bean
    public ObjectMapper jackson2ObjectMapper() {
        return JsonFiles.reader();
    }
}
