package com.samwan.kibetipay.shared.security;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.ExceptionTranslationFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, AdminRequestAudit audit,
                            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings)
            throws Exception {
        return http
                // After authentication, but wrap exception translation to see the final 403 on access denial.
                .addFilterBefore(new AdminAuditFilter(audit, mappings), ExceptionTranslationFilter.class)
                .csrf(csrf -> csrf.disable())                       // stateless JSON API
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Rendering an error is an internal dispatch to /error. Without this, denyAll
                        // below turns every unhandled exception into an empty 403. Direct requests
                        // to /error are still denied.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers("/actuator/**", "/api/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }

    @Bean
    UserDetailsService users(SecurityProperties props) {
        var manager = new InMemoryUserDetailsManager();
        props.users().forEach(u -> manager.createUser(User.withUsername(u.username())
                .password(u.password())
                .roles(u.roles().toArray(String[]::new))
                .build()));
        return manager;
    }
}
