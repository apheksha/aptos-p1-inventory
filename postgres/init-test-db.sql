-- Separate database for the JUnit suite, so tests never touch the harness data.
CREATE DATABASE inventory_test OWNER inventory;
