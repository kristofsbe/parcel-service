package be.kristofs.parcels.core.parcel;

/** A parcel is active until a split retires it; retired parcels stay for lineage. */
public enum ParcelStatus {
  ACTIVE,
  RETIRED
}
