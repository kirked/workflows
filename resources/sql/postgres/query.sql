-- Text equality repeats the indexed prefix: the index is on left(text_value, 100).
-- :snip text-eq
left(:i:col, 100) = left(:v, 100) AND :i:col = :v
