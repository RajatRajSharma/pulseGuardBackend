package com.pulseguard.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

@SpringBootApplication
public class BackendApplication {

	public static void main(String[] args) {
		// Windows reports the old zone name "Asia/Calcutta", which Postgres 16 rejects.
		// Run the whole app in UTC (also the normal choice for servers). Must run BEFORE Spring starts.
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		SpringApplication.run(BackendApplication.class, args);
	}

}
