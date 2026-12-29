package tw.lawflow.config;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;
import tw.lawflow.impact.RunRepository;

/** 職能分工：法遵審閱修改，主管核准發布。正式環境應改接 OIDC。 */
@Configuration
public class SecurityConfig {
    /** MCP 只接受單次評估的短效憑證；一般使用者帳號在這裡無效，憑證在 /api 也無效。 */
    @Bean
    @Order(1)
    SecurityFilterChain mcp(HttpSecurity http, RunRepository runs) throws Exception {
        var filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain next) throws ServletException, IOException {
                String h = req.getHeader(HttpHeaders.AUTHORIZATION);
                if (h != null && h.startsWith("Bearer "))
                    runs.authenticate(h.substring(7)).ifPresent(run -> {
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new UsernamePasswordAuthenticationToken(run, null, java.util.List.of()));
                        SecurityContextHolder.setContext(ctx);
                    });
                next.doFilter(req, res);
            }
        };
        return http.securityMatcher("/mcp", "/mcp/**").csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .addFilterBefore(filter, AuthorizationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().authenticated()).build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain chain(HttpSecurity http) throws Exception {
        return http
                .csrf(c -> c.disable()) // 無 cookie、無 session，只接受 Basic 標頭
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 不送 WWW-Authenticate，避免瀏覽器跳出原生登入視窗
                .httpBasic(b -> b.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .headers(h -> h.contentSecurityPolicy(p -> p.policyDirectives(
                        "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' blob:; font-src 'self'; form-action 'none'; base-uri 'none'; frame-ancestors 'none'")))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/app.js", "/app.css", "/icon.svg", "/fonts/*.woff2").permitAll()
                        .requestMatchers("/api/assessments/*/publish").hasRole("APPROVER")
                        .requestMatchers(HttpMethod.GET, "/api/**").hasAnyRole("LEGAL", "APPROVER")
                        .requestMatchers("/api/**").hasRole("LEGAL")
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() { return new RememberingPasswordEncoder(new BCryptPasswordEncoder(), java.time.Duration.ofMinutes(5), java.time.Clock.systemUTC()); }

    @Bean
    UserDetailsService users(LawflowProperties p, PasswordEncoder enc) {
        String hash = enc.encode(p.userPassword());
        return new InMemoryUserDetailsManager(
                User.withUsername("legal").password(hash).roles("LEGAL").build(),
                User.withUsername("approver").password(hash).roles("APPROVER").build());
    }
}
