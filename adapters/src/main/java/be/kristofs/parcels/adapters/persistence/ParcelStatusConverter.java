package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.parcel.ParcelStatus;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.util.Locale;

/** Stores {@link ParcelStatus} as the lower-case text the schema and the API use. */
@Converter
class ParcelStatusConverter implements AttributeConverter<ParcelStatus, String> {

  @Override
  public String convertToDatabaseColumn(ParcelStatus status) {
    return status.name().toLowerCase(Locale.ROOT);
  }

  @Override
  public ParcelStatus convertToEntityAttribute(String column) {
    return ParcelStatus.valueOf(column.toUpperCase(Locale.ROOT));
  }
}
