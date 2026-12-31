package dev.agenthold;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class AgentholdApplication {

	public static void main(String[] args) {
		SpringApplication.run(AgentholdApplication.class, args);
	}

}
