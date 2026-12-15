-- Tests write to their own database so they never touch development data.
CREATE DATABASE saga_test OWNER saga;
