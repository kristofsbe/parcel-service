-- Known-bad fixture: lint/check.sh must flag this file.
select a.id
from parcel a
join parcel b on ST_Overlaps(a.geom, b.geom);
# canary: gate-guard must fail on this change without the gate-change label
