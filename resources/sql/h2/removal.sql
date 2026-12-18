-- :name drop-partitions :? :1
-- No partitions on a single node; the rows are deleted instead.
SELECT CAST(NULL AS VARCHAR) AS dropped
