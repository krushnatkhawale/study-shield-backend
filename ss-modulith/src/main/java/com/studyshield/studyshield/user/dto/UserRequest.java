package com.studyshield.studyshield.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record UserRequest(
    @NotBlank(message = "Email is required")
    @Email(message = "Must be a valid email address") String email,
    String password,
    @NotBlank(message = "Name is required") String name,
    String phone,
    String role,
    String userType,
    boolean active
) {}
