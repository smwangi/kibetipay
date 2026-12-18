package com.samwan.kibetipay.shared.security;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** The security boundary supplies only the authenticated identity and safe request metadata. */
public interface AdminRequestAudit {
    void append(String actor, String action, @Nullable UUID targetId, int httpStatus);
}
