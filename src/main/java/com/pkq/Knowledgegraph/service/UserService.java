package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.LoginRequest;
import com.pkq.knowledgegraph.model.dto.LoginResponse;
import com.pkq.knowledgegraph.model.dto.RegisterRequest;

public interface UserService {
    void register(RegisterRequest request);
    LoginResponse login(LoginRequest request);
}