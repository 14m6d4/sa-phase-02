-- Schema-per-service: each service logs in as its own role and owns only its own schema.
-- Role passwords come from environment variables in Compose, falling back to local dev defaults.
-- Pre-initialize variables so psql interpolates '' even when an environment variable is unset.
\set sales_password ''
\set identity_password ''
\set catalogue_password ''
\getenv sales_password SALES_DB_PASSWORD
\getenv identity_password IDENTITY_DB_PASSWORD
\getenv catalogue_password CATALOGUE_DB_PASSWORD
SELECT coalesce(nullif(:'sales_password', ''), 'sales') AS sales_password,
       coalesce(nullif(:'identity_password', ''), 'identity') AS identity_password,
       coalesce(nullif(:'catalogue_password', ''), 'catalogue') AS catalogue_password \gset
SELECT format('CREATE ROLE sales LOGIN PASSWORD %L', :'sales_password') \gexec
CREATE SCHEMA sales AUTHORIZATION sales;
SELECT format('CREATE ROLE identity LOGIN PASSWORD %L', :'identity_password') \gexec
CREATE SCHEMA identity AUTHORIZATION identity;
SELECT format('CREATE ROLE catalogue LOGIN PASSWORD %L', :'catalogue_password') \gexec
CREATE SCHEMA catalogue AUTHORIZATION catalogue;
