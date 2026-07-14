package com.pkq.knowledgegraph;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("com.pkq.Knowledgegraph.mapper")
public class KnowledgegraphApplication {

    public static void main(String[] args) {
        SpringApplication.run(KnowledgegraphApplication.class, args);
    }

}
