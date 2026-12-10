package be.kristofs.parcels.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Starts the parcel service. */
@SpringBootApplication(scanBasePackages = "be.kristofs.parcels")
public class ParcelServiceApplication {

  public static void main(String[] args) {
    SpringApplication.run(ParcelServiceApplication.class, args);
  }
}
