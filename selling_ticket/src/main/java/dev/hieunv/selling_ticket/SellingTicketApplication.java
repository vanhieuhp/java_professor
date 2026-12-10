package dev.hieunv.selling_ticket;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class SellingTicketApplication {

	public static void main(String[] args) {
		SpringApplication.run(SellingTicketApplication.class, args);
	}

}
