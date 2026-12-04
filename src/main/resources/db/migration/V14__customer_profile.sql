-- Who a user is: the name and phone number that people recognise. Usernames stay the account key;
-- the phone number is how most customers identify each other (as on M-Pesa), so it is unique.
CREATE TABLE customer_profile (
    user_id     VARCHAR(64)  PRIMARY KEY,
    full_name   VARCHAR(100) NOT NULL CHECK (length(btrim(full_name)) >= 2),
    phone       VARCHAR(15)  NOT NULL CHECK (phone ~ '^[1-9][0-9]{7,14}$'),   -- international digits, no '+'
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL
);

CREATE UNIQUE INDEX ux_customer_profile_phone ON customer_profile (phone);
