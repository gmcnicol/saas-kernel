package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;

import java.util.Set;
import java.util.regex.Pattern;

/** Supported framework lifecycle implementations, not authority for arbitrary calls into those JARs. */
final class FrameworkApi {
    // Match bytes, not Maven names: a repacked framework must undergo ordinary registration discovery.
    static final Set<String> IMPLEMENTATIONS = Set.of(
            "78cd7cd7c104b6b87142c1b0bd902e1ce005b0245c3cefa8a06759148947200b", // tomcat-embed-core-11.0.22.jar
            "14034bfdf392b6ebec1b4bb6c1de29d604f0aa97251259a19d5f19af8719bb20", // jackson-databind-3.1.4.jar
            "2fc95a327578d3b2a81c3ff40e646a4a21e46b0153ccbbf91690142bf80d9661", // micrometer-observation-1.17.0.jar
            "1178f039e087884174e2affc46e484f4a8bd7f2a4e011d33dd9137709f740f80", // spring-aop-7.0.8.jar
            "6ec2e361a8872a71d8b1ff66f1bcb8cfa29fcc437931998919da7cecfb59b45b", // spring-beans-7.0.8.jar
            "b23951a3a7f867e38db4729b8594e1b72374516f386b1dd9cf4d5317d6d3f91f", // spring-boot-4.1.0.jar
            "10279d87ab47a9a41cb69c56fc69494a54a3b84f25c853141ed234d4832e85b4", // spring-boot-actuator-4.1.0.jar
            "1124c22bc848e5ed557fe4543698056ef7090f134f2ccbcafb3d6c18a5613b13", // spring-boot-actuator-autoconfigure-4.1.0.jar
            "0fcaa3050ba835ca6b3879f81cd48dc590a6262f53bbf10d2a95c70bf7c048ac", // spring-boot-autoconfigure-4.1.0.jar
            "ae208fe4ff07de13340080a1533635f529dc19cf2f5c2f2ccd3bdf34578b5438", // spring-boot-flyway-4.1.0.jar
            "cbd92b42254fe264a5d4556538049139aabbfdc367f5d06fb5b4cf97aa70fc18", // spring-boot-health-4.1.0.jar
            "f82c8913ea17a60630a5d26fa006cf79f28c7d920dbbef8760f5bc7053706fea", // spring-boot-http-converter-4.1.0.jar
            "10b6e63a40b257168854093f413eaab8b8a9afb7e989fcc7f6732b42c3f173d1", // spring-boot-jackson-4.1.0.jar
            "20b66fc7cffe830b51ce2cc36df77a0dd695cf197828902503e04492087c84b6", // spring-boot-jarmode-tools-4.1.0.jar
            "3b5aab97e72d8a15a40546c31365ed2090cf25451e18762add8ed22cbb4ead43", // spring-boot-jdbc-4.1.0.jar
            "2030f79dbc59c9d84f1f4d6d2a423b46a8ba5cc277cbda75ac54a436b3ea96fb", // spring-boot-micrometer-metrics-4.1.0.jar
            "1f4a7a9755b38470157316dcec8a9f19b1b89864c5f742149b8db0c517f41853", // spring-boot-micrometer-observation-4.1.0.jar
            "3293c4a9eae75755461ba2a5391670d1dec39bbef558906488f0a8410f978494", // spring-boot-micrometer-tracing-4.1.0.jar
            "4edb74ecc38fc40ff7b1d40dff1e2a81edead2fee425b90a48833e9d29732e73", // spring-boot-micrometer-tracing-opentelemetry-4.1.0.jar
            "cb25db212593a48f59134e5e0adc189d6aaf3acb6bdcee736fc312c7f9494e29", // spring-boot-opentelemetry-4.1.0.jar
            "d9d926224c738bd6152718c078134e3aea1057db4d6a452c37ad120893e0e4d6", // spring-boot-persistence-4.1.0.jar
            "5e30a3ea1d62c5ef2af5a8bcf31237583f216f40dbb0b76ec2eda72981ea2bac", // spring-boot-security-4.1.0.jar
            "5f694a7c6c357a87032bc92db0e7e0e03b64010f77892e5992c86b10f568a5ae", // spring-boot-servlet-4.1.0.jar
            "2826a5380675337f4c5b3e90db02279e68a2c9a7eb2b2ac312828c05fb827a9a", // spring-boot-sql-4.1.0.jar
            "011e662eb6f9f4a80c5dacf914cfca8a25a33fcd753736ec453dcf701337dd24", // spring-boot-tomcat-4.1.0.jar
            "5402dfeef5d6633b485d6ce8d1cfb2116c7a55e70f8f5dbd31b69ca43e006f13", // spring-boot-transaction-4.1.0.jar
            "ab21735a550cbfefaa4ad6ffbb1a891592580ef05ad729cd2025bc0245862b55", // spring-boot-webmvc-4.1.0.jar
            "a8541ccbd29f5a8db7e6092fa83463aa4d1c002fac07b8b5babe118ad6c4a3d3", // spring-boot-web-server-4.1.0.jar
            "1eb7d552414ebac00e30ab3e809138d810785f6d2c4271db77cdf0181f308f19", // spring-context-7.0.8.jar
            "726ba2a5130833644bdf267a55ff26e1f52e8dcc9aa1ffa06904ca9c14619f25", // spring-core-7.0.8.jar
            "3c97c38ab59c77ee886e08ccf8096f6bb58a1245f68dfed7a40e93f41c435f9a", // spring-expression-7.0.8.jar
            "7d6bbf130ed919d5f4f01ec0ea771ab59ac3936ab29f50fd3a705c0119871e32", // spring-jdbc-7.0.8.jar
            "3234035bb5ccd45a9367ce526723d6b8da501c5c3f725b54a98354f922c2e978", // spring-security-config-7.1.0.jar
            "f8cecce9e65db9fe9ea42ca92b04d6e4e4320ff9d492aa60b753716ea397262c", // spring-security-core-7.1.0.jar
            "6f6957548a28451712e53b94a3e77057735b2fcec04c99ca6dd555b574453a98", // spring-security-crypto-7.1.0.jar
            "1deee612104ce85ec815076b80578cd8e82c07067e122068f09fbfef860b3cb1", // spring-security-web-7.1.0.jar
            "57e8fdb6de949e7ec2617683fec03af0253bdbdf4bf3d2651a926a94413df283", // spring-tx-7.0.8.jar
            "4d4ed7ecb0453d25d735ea27d025ea36b003c3d29cb7d006bedd6d5188a2f5c0", // spring-web-7.0.8.jar
            "48f7e1e2d0d46e98ed3fa30d5a64cb1f7ed2aa339a82edcd87289ed8ff216f04"); // spring-webmvc-7.0.8.jar

    private static final Pattern PLATFORM_TYPES = Pattern.compile(
            "java/lang/(Object|Record|Enum|Iterable|Runnable|AutoCloseable|Comparable|String|StringBuilder|StringBuffer|"
            + "CharSequence|Number|Boolean|Character|Byte|Short|Integer|Long|Float|Double|Math|StrictMath|Throwable|Exception|"
            + "RuntimeException|IllegalArgumentException|IllegalStateException|NullPointerException|UnsupportedOperationException|"
            + "IndexOutOfBoundsException|ArithmeticException|NumberFormatException|AssertionError)"
            + "|java/math/(BigInteger|BigDecimal|MathContext|RoundingMode)"
            + "|java/time/(Instant|Clock|ZoneId|ZoneOffset|Duration|Period|Month|Year|YearMonth|DayOfWeek|LocalDate|LocalDateTime|"
            + "LocalTime|OffsetDateTime|OffsetTime|ZonedDateTime|format/DateTimeFormatter|temporal/ChronoUnit)"
            + "|java/net/(URI|URLEncoder|URLDecoder)|java/nio/charset/Charset"
            + "|java/util/(Objects|Arrays|Collections|Collection|List|ArrayList|LinkedList|Deque|ArrayDeque|Set|HashSet|LinkedHashSet|TreeSet|"
            + "Map|Map\\$Entry|HashMap|LinkedHashMap|TreeMap|EnumMap|EnumSet|Iterator|ListIterator|Spliterator|Comparator|Optional(Int|Long|Double)?|"
            + "Locale|Date|UUID|Base64(\\$Encoder|\\$Decoder)?|StringJoiner|NoSuchElementException|regex/(Pattern|Matcher)|"
            + "stream/(Stream|IntStream|LongStream|DoubleStream|Collectors|Collector)|logging/(Logger|Level)|"
            + "function/((Bi|Int|Long|Double)?(Consumer|Function|Predicate|Supplier)|UnaryOperator|BinaryOperator)|"
            + "concurrent/(Callable|BlockingQueue|ConcurrentHashMap|atomic/Atomic(Integer|Long|Boolean|Reference)))"
            + "|java/sql/(Connection|Statement|PreparedStatement|CallableStatement|ResultSet|ResultSetMetaData|Blob|Clob|NClob|SQLXML|"
            + "SQLException|Timestamp|Time|Date|Array|DriverManager)"
            + "|java/io/(IOException|UncheckedIOException|OutputStream|ByteArrayOutputStream|PrintStream|PrintWriter|Writer|StringWriter|CharArrayWriter)");

    // Being supplied by the JDK proves identity, not purity. JDBC effects and disclosure sinks
    // still go through their own checks; reflective execution, scripts and opaque schedulers do not qualify.
    static boolean platform(Method target) {
        String owner = target.owner();
        return switch (owner) {
            case "java/lang/Class" -> target.name().matches("cast|isInstance|isAssignableFrom|get(Name|SimpleName|CanonicalName)|isEnum");
            case "java/lang/System" -> target.name().matches("arraycopy|currentTimeMillis|nanoTime|identityHashCode|lineSeparator|getProperty|getenv|getLogger");
            case "java/lang/System$Logger" -> target.name().matches("log|logrb|isLoggable");
            case "java/lang/Thread" -> target.name().matches("currentThread|interrupt|interrupted|isInterrupted|sleep");
            case "java/beans/PropertyChangeSupport" -> target.name().equals("firePropertyChange");
            case "javax/sql/DataSource" -> target.name().equals("getConnection");
            default -> PLATFORM_TYPES.matcher(owner).matches();
        };
    }

    static boolean supports(Method target) {
        String name = target.name();
        return switch (target.owner()) {
            case "jakarta/servlet/http/HttpServletRequest", "jakarta/servlet/ServletRequest" -> name.equals("getParameter");
            case SPRING + "boot/SpringApplication" -> name.equals("run");
            case SPRING + "boot/security/autoconfigure/actuate/web/servlet/EndpointRequest" -> name.equals("to");
            case SPRING + "http/ResponseEntity" -> name.matches("ok|status|badRequest|notFound|noContent|created|accepted");
            case SPRING + "http/ResponseEntity$BodyBuilder", SPRING + "http/ResponseEntity$HeadersBuilder" ->
                    name.matches("body|build|contentType|location|header|headers");
            case SPRING + "jdbc/core/JdbcTemplate", SPRING + "jdbc/core/JdbcOperations",
                    SPRING + "jdbc/core/namedparam/NamedParameterJdbcTemplate",
                    SPRING + "jdbc/core/namedparam/NamedParameterJdbcOperations" ->
                    name.matches("<init>|execute|query.*|update|batchUpdate|call");
            case SPRING + "jdbc/core/simple/JdbcClient" -> name.matches("create|sql");
            case SPRING + "jdbc/core/simple/JdbcClient$StatementSpec" ->
                    name.matches("param|params|paramSource|query|update");
            case SPRING + "jdbc/core/simple/JdbcClient$MappedQuerySpec",
                    SPRING + "jdbc/core/simple/JdbcClient$ResultQuerySpec" ->
                    name.matches("list|single|optional|stream|set");
            case SPRING + "security/access/AccessDeniedException" -> name.equals("<init>");
            case SPRING + "security/config/annotation/web/builders/HttpSecurity" ->
                    name.matches("authorizeHttpRequests|build|csrf|httpBasic");
            case SPRING + "security/config/annotation/web/configurers/AuthorizeHttpRequestsConfigurer$AuthorizationManagerRequestMatcherRegistry" ->
                    name.matches("anyRequest|requestMatchers");
            case SPRING + "security/config/annotation/web/configurers/AuthorizeHttpRequestsConfigurer$AuthorizedUrl" ->
                    name.matches("authenticated|permitAll");
            case SPRING + "security/config/annotation/web/configurers/CsrfConfigurer" -> name.equals("ignoringRequestMatchers");
            case SPRING + "security/config/Customizer" -> name.equals("withDefaults");
            case SPRING + "security/core/Authentication" -> name.matches("getAuthorities|getName|isAuthenticated");
            case SPRING + "security/web/csrf/CsrfToken" -> name.matches("getParameterName|getToken");
            case SPRING + "transaction/support/TransactionTemplate" -> name.matches("<init>|execute|executeWithoutResult");
            case SPRING + "util/MultiValueMap" -> name.matches("get|getFirst");
            case SPRING + "web/util/HtmlUtils" -> name.equals("htmlEscape");
            case "io/micrometer/observation/Observation" -> name.matches("error|start|stop");
            case "tools/jackson/databind/JsonNode" -> name.matches("asText|at|forEach|get|has|isArray|isEmpty|isNull|"
                    + "isObject|isTextual|isValueNode|iterator|properties|propertyNames|size|textValue|toString");
            case "tools/jackson/databind/ObjectMapper" -> name.equals("readTree");
            default -> false;
        };
    }
}
