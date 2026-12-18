-- Older Hibernate-updated databases may lack the role constraint from V1.
-- Preserve every user and validate existing roles before adding the constraint.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'app_users'::regclass
          AND contype = 'c'
          AND convalidated
          AND pg_get_constraintdef(oid) IN (
              'CHECK (((role)::text = ANY ((ARRAY[''USER''::character varying, ''ADMIN''::character varying])::text[])))',
              'CHECK (((role)::text = ANY ((ARRAY[''ADMIN''::character varying, ''USER''::character varying])::text[])))'
          )
    ) THEN
        ALTER TABLE app_users ADD CONSTRAINT ck_app_users_role_values CHECK (role IN ('USER', 'ADMIN'));
    END IF;
END $$;
