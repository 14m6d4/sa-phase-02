-- Schema-per-service: each service logs in as its own role and owns only its own schema.
CREATE ROLE sales LOGIN PASSWORD 'sales';
CREATE SCHEMA sales AUTHORIZATION sales;
CREATE ROLE identity LOGIN PASSWORD 'identity';
CREATE SCHEMA identity AUTHORIZATION identity;
CREATE ROLE catalogue LOGIN PASSWORD 'catalogue';
CREATE SCHEMA catalogue AUTHORIZATION catalogue;
