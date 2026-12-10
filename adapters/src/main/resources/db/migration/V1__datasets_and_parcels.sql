-- Datasets and parcels. Geometry is EPSG:3812 (Belgian Lambert 2008) in metres on the 1 mm grid.
-- The overlap backstop trigger and the per-dataset advisory lock come in later migrations / code.

CREATE EXTENSION IF NOT EXISTS postgis;

CREATE TABLE dataset (
    id         uuid        PRIMARY KEY,
    name       text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE parcel (
    id               uuid                   PRIMARY KEY,
    dataset_id       uuid                   NOT NULL REFERENCES dataset (id),
    name             text                   NOT NULL,
    description      text,
    declared_area_m2 numeric,
    geom             geometry(Polygon, 3812) NOT NULL,
    version          bigint                 NOT NULL,
    status           text                   NOT NULL,
    parent_id        uuid                   REFERENCES parcel (id),
    created_at       timestamptz            NOT NULL DEFAULT now(),
    updated_at       timestamptz            NOT NULL DEFAULT now(),
    CONSTRAINT parcel_status_known CHECK (status IN ('active', 'retired')),
    CONSTRAINT parcel_version_positive CHECK (version >= 1),
    CONSTRAINT parcel_geom_valid CHECK (ST_IsValid(geom)),
    CONSTRAINT parcel_geom_has_area CHECK (ST_Area(geom) > 0),
    CONSTRAINT parcel_geom_no_holes CHECK (ST_NumInteriorRings(geom) = 0),
    CONSTRAINT parcel_declared_area_positive CHECK (declared_area_m2 IS NULL OR declared_area_m2 > 0)
);

CREATE INDEX parcel_geom_gist ON parcel USING gist (geom);
CREATE INDEX parcel_dataset_id ON parcel (dataset_id);
CREATE INDEX parcel_parent_id ON parcel (parent_id);
