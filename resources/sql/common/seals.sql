-- :name last-seal :? :1
SELECT seal_id, last_event_id, hash, created_at
FROM wf.seals
ORDER BY seal_id DESC
LIMIT 1

-- :name insert-seal :! :n
INSERT INTO wf.seals (seal_id, last_event_id, heads, root, prev_hash, hash, key_id, signature, created_at)
VALUES (:seal-id, :last-event-id, :heads, :root, :prev-hash, :hash, :key-id, :signature, :created-at)

-- :name list-seals :? :*
SELECT seal_id, last_event_id, heads, root, prev_hash, hash, key_id, signature, created_at
FROM wf.seals
WHERE seal_id > :after
ORDER BY seal_id

-- :name range-heads :? :*
-- Every event of the range; the sealer keeps the highest seq of each stream.
SELECT stream_id, seq, hash
FROM wf.events
WHERE event_id > :from AND event_id <= :to

-- :name unsealed :? :1
SELECT COUNT(*) AS n, MIN(recorded_at) AS oldest
FROM wf.events
WHERE event_id > :after

-- :name event-before :? :1
-- The event of a stream at `seq` in any period (the predecessor of a scan's first event).
SELECT seq, hash
FROM wf.events
WHERE stream_id = :stream-id AND seq = :seq

-- :name stream-exists :? :1
SELECT COUNT(*) AS n
FROM wf.events
WHERE stream_id = :stream-id
