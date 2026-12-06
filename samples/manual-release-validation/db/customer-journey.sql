-- Disposable customer journey seed. Deliberately fails if the table already exists.
CREATE TABLE customers (
    id BIGINT PRIMARY KEY,
    name TEXT NOT NULL
);

INSERT INTO customers (id, name) VALUES (1, 'alice'), (2, 'bob');
