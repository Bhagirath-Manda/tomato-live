package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.repositories.RestaurantRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.security.Role;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserAccountRepository userAccountRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserAccountRepository userAccountRepository,
                       RestaurantRepository restaurantRepository,
                       RiderRepository riderRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService) {
        this.userAccountRepository = userAccountRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthDtos.AuthResponse register(AuthDtos.RegisterRequest request) {
        String normalizedEmail = request.email().toLowerCase().trim();
        if (userAccountRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw ApiException.conflict("EMAIL_EXISTS", "An account with this email already exists");
        }

        Role role;
        try {
            role = Role.fromString(request.role());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_ROLE", "Role must be one of CUSTOMER, RESTAURANT, RIDER, ADMIN");
        }

        String userId = UUID.randomUUID().toString();
        String actorId = UUID.randomUUID().toString();
        String name = (request.displayName() != null && !request.displayName().isBlank())
                ? request.displayName().trim()
                : normalizedEmail.split("@")[0];

        if (role == Role.RESTAURANT) {
            double lat = request.lat() != null ? request.lat() : 12.9716;
            double lng = request.lng() != null ? request.lng() : 77.5946;
            GeoUtils.validateCoordinates(lat, lng);
            restaurantRepository.save(new Restaurant(actorId, name, lat, lng));
        } else if (role == Role.RIDER) {
            int capacity = request.capacity() != null ? request.capacity() : 2;
            riderRepository.save(new Rider(actorId, name, capacity));
        }

        UserAccount account = new UserAccount(
                userId,
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                role,
                actorId,
                name
        );
        userAccountRepository.save(account);

        String token = jwtService.issueToken(userId, actorId, normalizedEmail, role);
        return new AuthDtos.AuthResponse(token, userId, actorId, normalizedEmail, role.name());
    }

    @Transactional(readOnly = true)
    public AuthDtos.AuthResponse login(AuthDtos.LoginRequest request) {
        String normalizedEmail = request.email().toLowerCase().trim();
        UserAccount account = userAccountRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));

        if (!passwordEncoder.matches(request.password(), account.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        String token = jwtService.issueToken(
                account.getId(),
                account.getActorId(),
                account.getEmail(),
                account.getRole()
        );
        return new AuthDtos.AuthResponse(token, account.getId(), account.getActorId(), account.getEmail(), account.getRole().name());
    }
}
