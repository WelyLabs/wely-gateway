# wely-gateway

**Point d'entrée unique** de la plateforme [Wely Calendar](https://github.com/WelyLabs/wely-platform). Tout le trafic client — REST et RSocket — transite par ce service.

---

## Rôle

| | |
|---|---|
| **Port** | 8081 |
| **Responsabilités** | Routage · validation JWT · CORS · proxy RSocket |

La gateway est le **seul composant exposé publiquement**. Les services métier ne sont joignables que depuis l'intérieur du cluster.

---

## Stack

Java 25 · Spring Boot 4 · **Spring Cloud Gateway** (WebFlux) · OAuth2 Resource Server · Resilience4j · Redis

---

## Routage

```
                              ┌──────────────────────────────┐
  navigateur                  │      wely-gateway        │
      │                       │           :8081              │
      │  /api/v1/**           │                              │
      ├──────────────────────▶│  1. CORS                     │
      │  /rsocket             │  2. validation JWT           │
      │                       │  3. quota par appelant       │
      │                       │  4. circuit breaker          │
      │                       │  5. stripPrefix(2)           │
      └──────────────────────▶│  6. routage + retry          │
                              └──────────────┬───────────────┘
                                             │
        ┌──────────────┬───────────────┬─────┴─────────┬──────────────┐
        ▼              ▼               ▼               ▼              ▼
  /user-service  /social-service  /chat-service  /events-service  /rsocket
      :8082          :8083           :8084           :8086          :8084
```

| Route entrante | Cible | Filtres |
|---|---|---|
| `/api/v1/user-service/**` | wely-users | quota · breaker · `stripPrefix(2)` · `retry(3)` |
| `/api/v1/social-service/**` | wely-social | quota · breaker · `stripPrefix(2)` · `retry(3)` |
| `/api/v1/chat-service/**` | wely-chat | quota · breaker · `stripPrefix(2)` · `retry(3)` |
| `/api/v1/events-service/**` | wely-events | quota · breaker · `stripPrefix(2)` · `retry(3)` |
| `/rsocket`, `/rsocket/**` | wely-chat (WebSocket) | *aucun* |
| `/api/v1/*/internal/**` | none: **404**, never forwarded | `setStatus(404)` |

L'ordre des filtres n'est pas arbitraire. Le quota passe **avant** le breaker : un appelant qui
inonde la gateway est refoulé avant qu'on touche à quoi que ce soit en aval, budget d'échec du
breaker compris. Les `retry` se produisent **à l'intérieur** du breaker, donc une route réellement
tombée le fait déclencher plus tôt — c'est le comportement souhaitable.

La route RSocket ne porte aucun des trois, et c'est délibéré : tous comptent des requêtes, or un
WebSocket est **une** requête qui vit ensuite le temps de l'onglet. Un quota y plafonnerait le
nombre d'utilisateurs simultanés au lieu du volume d'appels, et le filtre du breaker lit l'échange
d'une manière qui casse la poignée de main d'upgrade. Protéger une connexion longue est un autre
problème, et compter des requêtes HTTP n'en est pas la réponse.

### Internal paths

`/api/v1/*/internal/**` is declared **before** the service routes and answers an empty 404 without forwarding anything (its URI, `no://op`, is not a scheme any routing filter handles). Internal endpoints, such as wely-users' deleted-users listing for the other services' reconciliation, are reached only inside the cluster, with their own `X-Internal-Secret`: even a leaked secret is useless from outside. Authentication still runs first, so a caller without a token gets 401.

### Résilience

| Mécanisme | Implémentation | Ce qu'il empêche |
|---|---|---|
| Circuit breaker | Resilience4j, une instance par route | Un service en panne retient une connexion de la gateway pour chaque appelant en attente jusqu'à expiration. La gateway épuise ses connexions avant que le service ne revienne : un service tombé emporte la plateforme. |
| Quota par appelant | `RedisRateLimiter`, clé = `sub` du JWT | Une boucle côté client qui consomme la capacité de tout le monde. |
| Time limiter | 10 s | Un service lent est un service en panne : sans cela, un aval qui accepte la connexion et ne répond jamais n'est jamais compté comme un échec. |

Breaker ouvert → `FallbackController` répond **503** en `ProblemDetail` RFC 7807, la même forme
que les services derrière. 503 et non 500 : la requête n'a jamais été tentée, rien n'est corrompu,
et réessayer plus tard est la bonne réponse — ce sur quoi un client peut agir.

La clé du quota est le `sub` du JWT, pas l'adresse IP : derrière un tunnel Cloudflare toutes les
requêtes arrivent de quelques adresses, un quota par IP serait donc partagé par tout le monde et un
seul utilisateur intensif étranglerait les autres.

Une panne Redis **ne bloque pas** le trafic. `RedisRateLimiter` intercepte l'échec et laisse passer
la requête en journalisant l'erreur : le pire cas est du trafic non compté pendant la panne, pas une
plateforme injoignable. C'est le bon compromis pour un quota — et la raison pour laquelle cela
mérite une alerte plutôt qu'une confiance aveugle.

### Le double préfixe

`stripPrefix(2)` retire `/api/v1`, mais **conserve** `/user-service`. Ce segment est réattaché côté service par sa propre configuration :

```java
@Configuration
@EnableWebFlux
public class WebConfig implements WebFluxConfigurer {
    @Override
    public void configurePathMatching(PathMatchConfigurer configurer) {
        configurer.addPathPrefix("/user-service",
                HandlerTypePredicate.forAnnotation(RestController.class));
    }
}
```

Conséquence : **un service répond sur le même chemin qu'il soit appelé via la gateway ou directement**, ce qui simplifie le développement local et le débogage. `/api/v1` reste le seul segment porté par la gateway, ce qui laisse la porte ouverte à un futur `/api/v2`.

### Le cas RSocket

RSocket over WebSocket n'est pas du HTTP requête/réponse : la gateway relaie la connexion sans l'interpréter, et l'authentification est déléguée à `wely-chat`, qui valide le JWT transmis dans la métadonnée d'authentification RSocket à chaque payload.

---

## Sécurité

```java
.csrf(ServerHttpSecurity.CsrfSpec::disable)      // API sans cookie de session
.cors(Customizer.withDefaults())
.authorizeExchange(exchanges -> exchanges
        .pathMatchers(HttpMethod.OPTIONS).permitAll()   // préflight
        .pathMatchers("/rsocket/**").permitAll()        // auth déléguée à wely-chat
        .pathMatchers("/public/**").permitAll()
        // appelé par l'Action Auth0 avant qu'aucun jeton n'existe ; wely-users vérifie X-Internal-Secret
        .pathMatchers(HttpMethod.POST, "/api/v1/user-service/profile/provision").permitAll()
        .anyExchange().authenticated())
.oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
```

Le principe est **deny by default** : toute route non listée exige un JWT valide. La gateway rejette les requêtes non authentifiées avant même de contacter un service.

### Validation du JWT derrière un ingress

Comme tous les services de la plateforme, la gateway configure séparément l'URL des clés et
l'émetteur attendu. Le fournisseur d'identité est **Auth0**, dont le tenant répond sur le domaine
personnalisé `auth.welylabs.app` : émetteur `https://auth.welylabs.app/`, clés publiques sous
`/.well-known/jwks.json`.

```properties
# récupération des clés : https://<tenant>/.well-known/jwks.json
spring.security.oauth2.resourceserver.jwt.jwk-set-uri=${OIDC_JWK_SET_URI}
# validation de l'émetteur : https://<tenant>/, slash final compris — Spring compare à l'identique
spring.security.oauth2.resourceserver.jwt.issuer-uri=${OIDC_ISSUER_URI}
```

Les deux restent dissociés : l'émetteur doit égaler l'`iss` du jeton à l'identique, alors que
les clés peuvent se lire à une autre adresse — utile à tout fournisseur placé derrière un ingress.

Le décodeur est composé explicitement pour valider à la fois l'émetteur et l'horodatage :

```java
OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(),
        JwtValidators.createDefaultWithIssuer(publicIssuer));
```

### CORS

Origines autorisées injectées par l'environnement (`CORS_ALLOWED_ORIGIN`, séparées par des virgules : le web et l'app mobile `capacitor://localhost` sur iOS, `https://localhost` sur Android), avec `allowCredentials(true)`. Origines exactes, pas de joker.

### OpenAPI

La gateway sert sa propre spécification, sans jeton :

| | |
|---|---|
| Spec JSON | `http://localhost:8081/v3/api-docs` |
| Swagger UI | `http://localhost:8081/swagger-ui.html` |

**Désactivée par défaut**, contrairement aux quatre services. Ceux-ci sont en `ClusterIP` :
leur documentation est inatteignable de l'extérieur par construction. La gateway, elle, est le
processus qu'atteint le tunnel Cloudflare, et les règles de chemin du tunnel sont configurées
dans Cloudflare, pas dans `wely-gitops-infra` — les manifestes ne peuvent donc pas garantir que
`/v3/api-docs` n'est pas joignable publiquement.

```properties
springdoc.api-docs.enabled=${SPRINGDOC_ENABLED:false}
springdoc.swagger-ui.enabled=${SPRINGDOC_ENABLED:false}
```

Les overlays `local` et `dev` posent `SPRINGDOC_ENABLED=true` ; `prod` ne le pose pas. Le profil
`dev` l'active aussi, pour un poste de travail.

Elle n'agrège pas les spécifications des services : chacun sert la sienne sur son propre port, en
interne au cluster. Un agrégateur supposerait que la gateway connaisse les chemins de
documentation de chaque service, alors qu'elle ne route délibérément que `/api/v1/<service>/**`
et `/rsocket`.

---

## Configuration

| Variable | Description |
|---|---|
| `USERS_API_URL` | URL interne de wely-users |
| `SOCIAL_API_URL` | URL interne de wely-social |
| `CHAT_API_URL` | URL interne de wely-chat |
| `CHAT_RSOCKET_URL` | URL WebSocket de wely-chat (`ws://…`) |
| `EVENTS_API_URL` | URL interne de wely-events |
| `CORS_ALLOWED_ORIGIN` | Origines autorisées, séparées par des virgules (défaut : `https://web.welylabs.app`) |
| `OIDC_ISSUER_URI` | Issuer Auth0 (`https://<tenant>/`, slash final) |
| `OIDC_JWK_SET_URI` | JWKS Auth0 (`https://<tenant>/.well-known/jwks.json`) |
| `REDIS_HOST` / `REDIS_PORT` | Compteurs de quota (défaut : `localhost:6379`) |
| `RATE_LIMIT_REPLENISH_RATE` | Débit soutenu par appelant, en req/s (défaut : 20) |
| `RATE_LIMIT_BURST_CAPACITY` | Rafale autorisée (défaut : 40) |

---

## Démarrage

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Le profil `dev` route vers `localhost` sur les ports 8082 à 8086 et autorise l'origine `http://localhost:4200`.

> **Il n'y a plus de commande unique qui lève toute la plateforme.** L'overlay `local` de
> `wely-gitops-infra` a été supprimé en novembre 2026 avec les bases qu'il déployait : depuis que
> PostgreSQL, Neo4j, MongoDB, Kafka et le stockage des photos sont des services managés (Neon,
> Aura, Atlas, Confluent Cloud, Cloudflare R2), un cluster local n'amorcerait qu'une coquille sans
> rien à interroger. Pour travailler sur ce service, pointe-le sur le tenant Auth0 de dev et
> donne-lui, par variables d'environnement, les URI de tes propres instances — les paliers gratuits de ces cinq services suffisent.

---

## Tests

```bash
./mvnw test
./mvnw test jacoco:report      # → target-maven/site/jacoco/
```

4 classes de test : configuration de sécurité, table de routage, démarrage du contexte.

> **Note build :** ce service produit dans `target-maven/` et non `target/`.

---

## Limites connues

- **Les seuils du breaker sont uniformes.** Une même configuration pour les cinq routes, alors que
  `wely-social` interroge Neo4j et `wely-users` PostgreSQL : leurs latences normales n'ont pas de
  raison d'être jugées au même étalon. À différencier une fois qu'il existe des mesures.
- **Le quota est par instance de Redis, pas par utilisateur authentifié au sens fort.** Une requête
  sans jeton retombe sur l'adresse de l'appelant, partagée derrière le tunnel Cloudflare.
- **Route fantôme** : `/api/v1/media-service/**` pointe vers un service supprimé du projet. La
  supprimer touche aussi `wely-gitops-infra`, qui injecte `MEDIA_API_URL`.
- **Redis n'est pas répliqué** : un seul pod, sans persistance. Acceptable pour des compteurs de
  quota — les perdre ne fait que remettre quelques appelants à zéro.
- **Pas de test d'intégration du quota.** Le comportement du limiteur face à un vrai Redis n'est pas
  couvert : il faudrait Testcontainers pour observer un 429.
