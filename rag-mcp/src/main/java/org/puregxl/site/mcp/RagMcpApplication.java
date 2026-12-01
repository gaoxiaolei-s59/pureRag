package org.puregxl.site.mcp;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@MapperScan("org.puregxl.site.mcp.dao.mapper")
@SpringBootApplication
public class RagMcpApplication {

    public static void main(String[] args) {
        SpringApplication.run(RagMcpApplication.class, args);
    }
}
