package com.naveed.tomato_live.auth;

import java.util.UUID;

public record CurrentUser(UUID id, String role) {}
