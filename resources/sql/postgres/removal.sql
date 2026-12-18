-- :name drop-partitions :? :1
-- Past months only; fails while a derived table still holds rows of the month.
SELECT wf.drop_partitions(:period) AS dropped
