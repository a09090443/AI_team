package com.zipe.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.*;

@SpringBootApplication(exclude=UserDetailsServiceAutoConfiguration.class)
@EnableScheduling
public class Center {
    public static void main(String[] args) { SpringApplication.run(Center.class,args); }

    static final Set<String> ACTIONS=Set.of("check","backup","verify","restore","restart");
    record Agent(String id,String host,String name,String fingerprint,String mode,Set<String> actions) {}
    record User(String name,String hash,String role,Set<String> instances) {
        boolean sees(String id) { return instances.contains(id) || instances.contains("*"); }
        boolean writes(String id) { return sees(id) && !role.equals("viewer"); }
    }
    record Policy(List<Agent> agents,List<User> users) {
        Agent find(String id) { return agents.stream().filter(a->a.id.equals(id)).findFirst().orElse(null); }
    }

    static class Access {
        final Path file;
        final ObjectMapper json;
        Access(Path file,ObjectMapper json) { this.file=file; this.json=json; read(); }

        // Atomic replacement of the policy takes effect on the next request, including outstanding polls.
        Policy read() {
            try {
                Policy p=json.readValue(Files.readAllBytes(file),Policy.class);
                Set<String> ids=new HashSet<>(), fingerprints=new HashSet<>(), names=new HashSet<>(), hashes=new HashSet<>();
                for (Agent a:p.agents) {
                    if (!a.id.matches("[a-zA-Z0-9_-]{1,80}") || !ids.add(a.id) ||
                        !a.host.matches("[a-zA-Z0-9_.-]{1,100}") || a.name.isBlank() || a.name.length()>100 ||
                        !a.fingerprint.matches("[0-9a-f]{64}") || !fingerprints.add(a.fingerprint) ||
                        !Set.of("monitor","managed").contains(a.mode) || !ACTIONS.containsAll(a.actions) ||
                        a.mode.equals("monitor") && !a.actions.isEmpty()) throw new IllegalArgumentException();
                }
                for (User u:p.users) {
                    if (!u.hash.matches("[0-9a-f]{64}") || !hashes.add(u.hash) || !names.add(u.name) ||
                        !u.name.matches("[a-zA-Z0-9_.-]{1,80}") || u.instances==null ||
                        !Set.of("viewer","operator","admin").contains(u.role)) throw new IllegalArgumentException();
                }
                return p;
            } catch (Exception e) {
                throw new IllegalStateException("管理授權檔無效，停止授權");
            }
        }
    }
    @Bean Access access(ObjectMapper json) { return new Access(Path.of(System.getenv("CENTER_POLICY")),json); }

    static String digest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Bean SecurityFilterChain security(HttpSecurity http,Access access) throws Exception {
        var auth=new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
                    throws ServletException,IOException {
                String uri=req.getRequestURI();
                if (!req.isSecure()) { res.sendError(403); return; }
                if (uri.startsWith("/api/")) {
                    Object who=null;
                    String role="USER";
                    try {
                        Policy p=access.read();
                        if (uri.startsWith("/api/agent/")) {
                            role="AGENT";
                            var certs=(X509Certificate[])req.getAttribute("jakarta.servlet.request.X509Certificate");
                            if (certs!=null && certs.length>0) {
                                certs[0].checkValidity();
                                String fp=digest(certs[0].getEncoded());
                                who=p.agents.stream().filter(a->a.fingerprint.equals(fp)).findFirst().orElse(null);
                            }
                        } else {
                            String value=req.getHeader("Authorization");
                            if (value!=null && value.startsWith("Bearer ")) {
                                String hash=digest(value.substring(7).getBytes(StandardCharsets.UTF_8));
                                who=p.users.stream().filter(u->u.hash.equals(hash)).findFirst().orElse(null);
                            }
                        }
                    } catch (Exception invalid) { res.sendError(403); return; }
                    if (who==null || (!req.getMethod().equals("GET") &&
                            (!"application/json".equals(req.getContentType()) || req.getContentLengthLong()<0 ||
                            req.getContentLengthLong()>32768))) { res.sendError(403); return; }
                    SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(who,null,List.of(new SimpleGrantedAuthority(role))));
                }
                chain.doFilter(req,res);
            }
        };
        return http.sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .csrf(c->c.disable()).requestCache(c->c.disable())
            .headers(h->h.contentSecurityPolicy(c->c.policyDirectives(
                "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'")))
            .addFilterBefore(auth, AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(r->r.dispatcherTypeMatchers(DispatcherType.ASYNC,DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/agent/**").hasAuthority("AGENT")
                .requestMatchers("/api/**").hasAuthority("USER")
                .requestMatchers("/","/index.html","/assets/**").permitAll().anyRequest().denyAll()).build();
    }
}
