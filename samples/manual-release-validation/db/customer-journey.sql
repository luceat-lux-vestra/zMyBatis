-- Disposable customer journey seed. Deliberately fails if the table already exists.
CREATE TABLE public.customers (
    id BIGINT PRIMARY KEY,
    name TEXT NOT NULL
);

INSERT INTO public.customers (id, name) VALUES (1, 'alice'), (2, 'bob');
