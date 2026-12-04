package com.samwan.kibetipay.customer.internal;

import com.samwan.kibetipay.customer.CustomerDirectory;
import com.samwan.kibetipay.shared.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
class CustomerController {

    private final CustomerLookup lookup;
    private final CustomerProfiles profiles;

    CustomerController(CustomerLookup lookup, CustomerProfiles profiles) {
        this.lookup = lookup;
        this.profiles = profiles;
    }

    /** Exact phone number or username. Always 200: the {@code match} says what was found. */
    @GetMapping("/api/customers/lookup")
    CustomerLookup.Result lookup(@RequestParam @NotBlank @Size(max = 64) String q) {
        return lookup.lookup(CurrentUser.id(), q);
    }

    /** The caller's own profile; name and phone are null when none is on file yet. */
    @GetMapping("/api/customers/me")
    Me me() {
        String me = CurrentUser.id();
        return profiles.profile(me).map(p -> new Me(me, p.fullName(), p.phone())).orElse(new Me(me, null, null));
    }

    /** Staff record a customer's name and phone (after KYC). */
    @PutMapping("/api/admin/customers/{userId}")
    CustomerDirectory.Profile save(@PathVariable @Size(max = 64) String userId, @Valid @RequestBody ProfileRequest body) {
        return profiles.save(userId, body.fullName(), body.phone());
    }

    record Me(String userId, String fullName, String phone) {}

    record ProfileRequest(@NotBlank @Size(max = 100) String fullName, @NotBlank @Size(max = 20) String phone) {}
}
