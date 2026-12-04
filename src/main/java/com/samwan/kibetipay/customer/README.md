# Customer

Names and phone numbers, and the lookup that confirms who someone is before money or a loan offer goes to them.

- `customer_profile` (V14) holds one full name and one phone number per user. The username stays the account key in every other module; the phone number is unique, because it is how most customers identify each other.
- `GET /api/customers/lookup?q=` takes an exact phone number (0712 345 678, +254712345678, 254712345678) or username and answers `FOUND`, `NO_WALLET`, `NOT_FOUND` or `SELF`, with the `userId` to use in the follow-up request, a masked name ("Bob K.") and a masked phone ("0712 ••• 678"). It never matches partial input, so it confirms a person the caller already knows rather than listing customers. Each user may look up 30 times a minute (429 `too_many_lookups` after that). The limit is kept in memory per instance.
- `GET /api/customers/me` returns the caller's own profile; `PUT /api/admin/customers/{userId}` lets staff record a name and phone after KYC (`invalid_name`, `invalid_phone`, 409 `phone_in_use`).
- Other modules use `CustomerDirectory` for the profile. The dev seeder gives the demo users made-up numbers 0700 000 101 to 104.

Not done: customers can't change their own phone number (that needs OTP verification), and lookups aren't audited.
