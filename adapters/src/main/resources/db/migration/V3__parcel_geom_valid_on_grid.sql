-- Validity on the integer-millimetre copy as well as on metres (see ADR-012, ADR-014).
-- Named to sort after parcel_geom_valid: PostgreSQL checks CHECK constraints in name order, so
-- ordinary invalid rings keep reporting parcel_geom_valid.
-- In metres most grid points are not exact doubles, so GEOS can call a ring valid that touches
-- itself exactly (in mm) on a long edge, e.g. fixtures validate.json/exact-long-edge-touch.
-- Core refuses such rings before any write; this keeps a direct SQL insert from storing one.
ALTER TABLE parcel
    ADD CONSTRAINT parcel_geom_valid_on_grid CHECK (ST_IsValid(geom_mm));
