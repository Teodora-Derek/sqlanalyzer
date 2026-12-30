package com.sofiauni.demo;

import org.springframework.boot.SpringApplication;

public class TestSqlanalyzerApplication {

	public static void main(String[] args) {
		SpringApplication.from(DemoApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
