-- Snippets for wf.query; each returns a fragment, never a whole statement.
-- Columns are identifiers from the entity registry; values are always bound.

-- :snip eq
:i:col = :v

-- :snip neq
:i:col <> :v

-- :snip gt
:i:col > :v

-- :snip gteq
:i:col >= :v

-- :snip lt
:i:col < :v

-- :snip lteq
:i:col <= :v

-- :snip like
:i:col LIKE :v ESCAPE '\'

-- Case-insensitive and negated forms, for names and descriptions that Camunda compares so.
-- :snip ieq
LOWER(:i:col) = LOWER(:v)

-- :snip ineq
LOWER(:i:col) <> LOWER(:v)

-- :snip ilike
LOWER(:i:col) LIKE LOWER(:v) ESCAPE '\'

-- :snip inlike
LOWER(:i:col) NOT LIKE LOWER(:v) ESCAPE '\'

-- :snip nlike
:i:col NOT LIKE :v ESCAPE '\'

-- :snip nin
:i:col NOT IN (:v*:vs)

-- :snip in
:i:col IN (:v*:vs)

-- :snip is-null
:i:col IS NULL

-- :snip is-not-null
:i:col IS NOT NULL

-- :snip order-asc
:i:col ASC NULLS LAST

-- :snip order-desc
:i:col DESC NULLS LAST

-- Keyset paging: the order columns all run the same way, so one row comparison works.
-- :snip after-asc
(:i*:cols) > (:v*:vals)

-- :snip after-desc
(:i*:cols) < (:v*:vals)

-- :snip page
OFFSET :offset ROWS FETCH FIRST :limit ROWS ONLY

-- :snip offset-only
OFFSET :offset ROWS
