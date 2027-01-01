-- Runs at every start, after the migrations. V4 sets the password of the application's role only when it
-- creates the role, so a changed SETTLE_DB_PASSWORD would lock the application out.
DO $$
BEGIN
    -- Instances that start together take turns: PostgreSQL refuses two changes of one role at once.
    PERFORM pg_advisory_xact_lock(hashtext('settle_app password'));
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'settle_app') THEN
        EXECUTE format('ALTER ROLE settle_app PASSWORD %L', '${settle_app_password}');
    END IF;
END;
$$;
