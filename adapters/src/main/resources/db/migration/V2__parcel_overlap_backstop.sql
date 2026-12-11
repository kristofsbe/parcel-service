-- Backstop for "no two active parcels in a dataset share interior area" (see ADR-005).
-- The real guard is the per-dataset advisory lock taken by every write path. This trigger checks
-- the final state at commit; under READ COMMITTED it cannot see another transaction's uncommitted
-- rows, so on its own it does not stop two concurrent writers.
-- Overlap = interiors intersect: ST_Intersects AND NOT ST_Touches (containment and equality count,
-- shared edges and corners do not).

-- Predicates run on an integer-millimetre copy. In metres most grid points are not exact doubles,
-- so a vertex lying exactly (in mm) on a neighbour's slanted edge is often a hair inside it and
-- the predicate reports a sliver overlap. Integers are exact doubles, so GEOS decides exactly.
-- SRID 0: the copy is a computation space, not EPSG:3812.
ALTER TABLE parcel
    ADD COLUMN geom_mm geometry(Polygon)
        GENERATED ALWAYS AS (ST_SnapToGrid(ST_SetSRID(ST_Scale(geom, 1000, 1000), 0), 1)) STORED;

CREATE INDEX parcel_geom_mm_gist ON parcel USING gist (geom_mm);

CREATE FUNCTION parcel_no_overlap() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    other uuid;
BEGIN
    -- Deferred: re-read the row as it is now (it may have changed or gone since the event).
    SELECT p.id
      INTO other
      FROM parcel me
      JOIN parcel p
        ON p.dataset_id = me.dataset_id
       AND p.id <> me.id
       AND p.status = 'active'
       AND p.geom_mm && me.geom_mm
       AND ST_Intersects(p.geom_mm, me.geom_mm)
       AND NOT ST_Touches(p.geom_mm, me.geom_mm)
     WHERE me.id = NEW.id
       AND me.status = 'active'
     ORDER BY p.id
     LIMIT 1;

    IF other IS NOT NULL THEN
        RAISE EXCEPTION USING
            ERRCODE = 'exclusion_violation',
            CONSTRAINT = 'parcel_no_overlap',
            MESSAGE = format('parcel %s overlaps parcel %s in dataset %s', NEW.id, other, NEW.dataset_id);
    END IF;
    RETURN NULL;
END
$$;

-- Every column the check reads: an id change queues a check for the new id (the insert's own
-- check looks the row up by its old id and finds nothing).
CREATE CONSTRAINT TRIGGER parcel_no_overlap
    AFTER INSERT OR UPDATE OF id, geom, status, dataset_id ON parcel
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION parcel_no_overlap();
