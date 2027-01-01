package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;

import java.util.Map;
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
            "48f7e1e2d0d46e98ed3fa30d5a64cb1f7ed2aa339a82edcd87289ed8ff216f04", // spring-webmvc-7.0.8.jar
            // Boot 4.1.4 / Modulith 2.1.1: see docs/framework-qualification.md and the framework Invoker fixture.
            "fee219cab933205bfcebf35a6a4d840d5ec5d09a34d3e82d2f040c24d396cecb", // spring-aspects-7.0.12.jar
            "eb04ece1d698254b9b488dca9c330023ed99074f8b32e7e00fdedb0dcf9336b0", // spring-orm-7.0.12.jar
            "99fa426cf4fe7ee43103ec61f2c7a1ca80204c211d559acb0e795ff2eb97de0f", // spring-security-oauth2-resource-server-7.1.4.jar
            "925583a256e5be730f9b58b86c76f63ab25f26e1a43ff52544de60418653a229", // jackson-databind-3.1.9.jar
            "fe8e64d39212ee41699d7878c1b5aababd97484891be6bbc4cb02c4da0d02851", // micrometer-observation-1.17.4.jar
            "1a0278668b6668ca949c942e840b981eb0db6516e7d6f6497ba2fc518be71d92", // spring-aop-7.0.12.jar
            "41941fd5b9c496ebfb7592bd6e03a127584efe705e5f596e43c1291c1240bbba", // spring-beans-7.0.12.jar
            "28c9bafe94e6d85199456a823627694769f99e265d15062a70a31434571e60c7", // spring-boot-4.1.4.jar
            "3762cbf4b8fd134c46aa4b2562ef299cd77230339845f3d56d545b05a8a1b444", // spring-boot-actuator-4.1.4.jar
            "b913a3d16bb4ca9f16af7988a258136f803fec709a253fe149d578716b2b7748", // spring-boot-actuator-autoconfigure-4.1.4.jar
            "5751040ef2575439da0e05cacc936535a89c507ce44c1b2b5fff06694db1dca8", // spring-boot-autoconfigure-4.1.4.jar
            "c88c8ade55928052e873880e4bb84b284e1c5f8088f2061b4df578277c16ed1e", // spring-boot-data-commons-4.1.4.jar
            "9d6f7dce989b6164e2adbb84502cc43b96757cb95bb82bd1c8458f1be6000e74", // spring-boot-data-jpa-4.1.4.jar
            "5acc980003b2521c4a4ef3f8ea7f109ce70f349c6852435001358d158962373e", // spring-boot-flyway-4.1.4.jar
            "d218ad8302661dbbf501a8faf7d787a74d4cbeb19f1de5c9bd3196427944281a", // spring-boot-health-4.1.4.jar
            "e6dbd34db57462f5005df05c0f5890b56823efd80df755ba07297ca2ff80f4ca", // spring-boot-hibernate-4.1.4.jar
            "d7c5de6c6fa85dadf8c9fb9e367cab887187f9c2ad9e54800fc42faf91906f06", // spring-boot-http-converter-4.1.4.jar
            "e13b04bcf0b292d9a873a1f9593edb88157ebadacc95c094daefada50a5032a1", // spring-boot-jackson-4.1.4.jar
            "a82b69183b3355d0cb143a685a79acaceda56dea128e85ea47b99aedbf1a07d4", // spring-boot-jarmode-tools-4.1.4.jar
            "ecf327d7fa3621c98847764f70a3b735295d0c1a9f46dc8118784300eaa9ce5a", // spring-boot-jdbc-4.1.4.jar
            "2f65e9fed820d407dabb1969e8a3720d29edb1f4a6c1a013e05318206a76c829", // spring-boot-jpa-4.1.4.jar
            "55e6cfe7740cd0698a4c2fa61217b765f5bc62b3650bc3a49a5d55cc64518457", // spring-boot-micrometer-metrics-4.1.4.jar
            "40f051ba0e6a1a19026ecae25f4440a834ec32b598ef34ee091627b5deb3ba53", // spring-boot-micrometer-observation-4.1.4.jar
            "dff082c7a363a1dc86861ffda2b758bb9b8d39e5626e59f7c360c5230b24dc4e", // spring-boot-micrometer-tracing-4.1.4.jar
            "b431aa64f5414fa639514bbd286970f6085dd577a5c28ed97135c6cffca4da20", // spring-boot-micrometer-tracing-opentelemetry-4.1.4.jar
            "e72e63ac3af90f7f70da5d25e196b34c51ada7523fb269c96a8ca75c033a2f97", // spring-boot-opentelemetry-4.1.4.jar
            "4e7841425e4b4374565392229dfc306a87dc7bc4c67dc3e2ebbdff65ca83096d", // spring-boot-persistence-4.1.4.jar
            "c7b72ee83b0cc0cd474a5453eaaae107d4115d7261af0a575f07d81f0a125aee", // spring-boot-security-4.1.4.jar
            "36ca7348f93c3523aa0c7df7dca21edd1bb26ae9beecac895bce24e90a403829", // spring-boot-security-oauth2-resource-server-4.1.4.jar
            "f8ca894a513ace8f530aeee479529e09e24d90b1d37cf1daf3d9f47a19588a58", // spring-boot-servlet-4.1.4.jar
            "f11a442f9a576f5b43b2bfd3ad8a0721d3ca5943890d6c61c141f100b6e40c99", // spring-boot-sql-4.1.4.jar
            "1f51bf4dcb6b77390a0a11be7483a220c0c2d62261627c6ed46866fac622527f", // spring-boot-thymeleaf-4.1.4.jar
            "b6622d1e408e4147607a35d2a394993cc37446f87e6299ec75a5bd2fa8d7a594", // spring-boot-tomcat-4.1.4.jar
            "d77479bd52c5f25e833b55216572c16c236a89e7f3e5053ab55a648bd370d2b0", // spring-boot-transaction-4.1.4.jar
            "b4b856e93712619eb1b7435e8af29e20f15a411cf715569dae0fc31be6e8bac2", // spring-boot-validation-4.1.4.jar
            "4110c08806f28cd6b72895899300f44edea8527f5cd06a67423d861522511111", // spring-boot-web-server-4.1.4.jar
            "1944827136575d1fe5af2bbc9441f44e47013ca2c40d40d0413ae098f56ad454", // spring-boot-webmvc-4.1.4.jar
            "5697d1ce7fbe6b8477a634dc823152c585982e9e89ee5b42092781d4456437dd", // spring-context-7.0.12.jar
            "b3e8b293e671feac44cafc19453efc3ddc67d2f69ac98a2a4345f2c573d8e2ec", // spring-core-7.0.12.jar
            "51c68bd437ea14c98fd1cad7c40fae1afe0c8dff8a14e241760f0a8313584c61", // spring-data-commons-4.1.4.jar
            "a923bace42d05230d4aaf165db2c6badcaa135901f49a0d50f9efcab2af9f9a4", // spring-data-jpa-4.1.4.jar
            "a267c8e919147b561d3fcfa9a8ba8cf2a155ac8e0516b9580788c5a57263c5ac", // spring-expression-7.0.12.jar
            "05c7ed86645214d64857729838e9c331b32cf49d71a702d0e31fbda5e04e376f", // spring-jdbc-7.0.12.jar
            "49f749e1461ad8024cd3e987bbe9b3b3d5dd1cf31034b59c60dda4b9fb41c3e4", // spring-modulith-actuator-2.1.1.jar
            "235b6d0a3cc43c2b5ece010df0e34a69bc0662982d4de9cc741185c73bff6c4a", // spring-modulith-core-2.1.1.jar
            "ba89cc2edefc997ddab319aa0839709ab3647108296f53e00fcb1d13e91fef42", // spring-modulith-moments-2.1.1.jar
            "3c946cd7df1b701b9b6a922f14ab9d76d47dcab0f46b9ac30e06ebf9656df18e", // spring-modulith-observability-core-2.1.1.jar
            "a70f9e6437ce9d640bdce1914857456e12333f3cede588974641da09bcc08d10", // spring-modulith-runtime-2.1.1.jar
            "58fe0a922eb6b9a5f1d24bcfb09012dccc1db7388668abb4ed9167f3e50de75b", // spring-security-config-7.1.4.jar
            "b78d4d1c5906cc75f28c1cb3a6c8244b65874222a677e0720f29276cafde2e2e", // spring-security-core-7.1.4.jar
            "0927882aadae5056721a56f260a460598883c150b29aaf4172ddd367170f18d3", // spring-security-crypto-7.1.4.jar
            "9fd41da6bb2da054df2ff229932f4cd827f1266f4c82f117d55c600511d424e9", // spring-security-web-7.1.4.jar
            "306ed18e1bcad44343d45edc01191209f4efc30ec272ebd004f186a4ab6c1f90", // spring-tx-7.0.12.jar
            "9515099502f25beae577ccb1dc59cb52e98ad728679d5a403c63b6f735a7085a", // spring-web-7.0.12.jar
            "1dbd085b0107fcecfd03ca2328d42683ddc1111627748ea819594a8c9eeef369", // spring-webmvc-7.0.12.jar
            "0743278a16033d44e83f70dd26f5a7cfad2d8d7f6068c76cfc3201c89a1323a9"); // tomcat-embed-core-11.0.30.jar

    // These optional beans are not automatic roots. No calls are approved, even in the exact JARs.
    // See docs/framework-qualification.md for the activation and effect review.
    static final Map<String, Set<String>> OPTIONAL_ROOTS = Map.of(
            "e382a714b5c191df94eb9b9ecaf38725ba520e8b60ff85c3b0f68a47eb83aba9", Set.of( // spring-messaging 7.0.12
                    SPRING + "messaging/core/CachingDestinationResolverProxy",
                    SPRING + "messaging/handler/annotation/support/DefaultMessageHandlerMethodFactory",
                    SPRING + "messaging/handler/invocation/AbstractMethodMessageHandler",
                    SPRING + "messaging/handler/invocation/reactive/AbstractMethodMessageHandler",
                    SPRING + "messaging/simp/config/AbstractMessageBrokerConfiguration",
                    SPRING + "messaging/simp/user/UserRegistryMessageHandler"),
            "3c04b28337409e2ee27ddf5e7d4cff8818ae5f8f493bf77b6ac92502050802e5", Set.of( // spring-context-support 7.0.12
                    SPRING + "cache/jcache/JCacheManagerFactoryBean",
                    SPRING + "cache/jcache/config/AbstractJCacheConfiguration",
                    SPRING + "cache/jcache/config/ProxyJCacheConfiguration",
                    SPRING + "cache/jcache/interceptor/DefaultJCacheOperationSource",
                    SPRING + "cache/jcache/interceptor/JCacheAspectSupport",
                    SPRING + "cache/transaction/TransactionAwareCacheManagerProxy",
                    SPRING + "mail/javamail/ConfigurableMimeFileTypeMap",
                    SPRING + "scheduling/quartz/CronTriggerFactoryBean",
                    SPRING + "scheduling/quartz/JobDetailFactoryBean",
                    SPRING + "scheduling/quartz/MethodInvokingJobDetailFactoryBean",
                    SPRING + "scheduling/quartz/SchedulerAccessorBean",
                    SPRING + "scheduling/quartz/SchedulerFactoryBean",
                    SPRING + "scheduling/quartz/SimpleThreadPoolTaskExecutor",
                    SPRING + "scheduling/quartz/SimpleTriggerFactoryBean",
                    SPRING + "ui/freemarker/FreeMarkerConfigurationFactoryBean"));

    // Runtime closure of the stock decoder construction only. Not general framework implementations.
    static final Set<String> DECODER_DEPENDENCIES = Set.of(
            "f8ead8943401081dea0aa824b5b1ba40a0e4ed297a572a0f02258150a0b62357", // commons-logging-1.3.6.jar
            "33152ea83ec50d22706fdaf3b07acbcd716f9a68edcabdd7c4d02843cbdcdcf6", // nimbus-jose-jwt-10.9.1.jar
            "1fc6d95259fce6c7a6add90aaf33a26761b8bc8f1207d5f3701b819ad32eb27b", // micrometer-commons-1.17.4.jar
            "fe8e64d39212ee41699d7878c1b5aababd97484891be6bbc4cb02c4da0d02851", // micrometer-observation-1.17.4.jar
            "070d75f261fe4c5b8202508366715f7f2d4660f88c8ef7e6d3575e48c9683b66", // jspecify-1.0.1.jar
            "b78d4d1c5906cc75f28c1cb3a6c8244b65874222a677e0720f29276cafde2e2e", // spring-security-core-7.1.4.jar
            "0927882aadae5056721a56f260a460598883c150b29aaf4172ddd367170f18d3", // spring-security-crypto-7.1.4.jar
            "79ff7a7148c2fd0b0cafab6ca9e076fdbfa1dac4f432a9c3fe1a9eff0f699f9b", // spring-security-oauth2-core-7.1.4.jar
            "e9d532470d1ac2cd17aafad7721323b810d844dc5f93117a98b159c34f9725bf", // spring-security-oauth2-jose-7.1.4.jar
            "1a0278668b6668ca949c942e840b981eb0db6516e7d6f6497ba2fc518be71d92", // spring-aop-7.0.12.jar
            "41941fd5b9c496ebfb7592bd6e03a127584efe705e5f596e43c1291c1240bbba", // spring-beans-7.0.12.jar
            "5697d1ce7fbe6b8477a634dc823152c585982e9e89ee5b42092781d4456437dd", // spring-context-7.0.12.jar
            "b3e8b293e671feac44cafc19453efc3ddc67d2f69ac98a2a4345f2c573d8e2ec", // spring-core-7.0.12.jar
            "a267c8e919147b561d3fcfa9a8ba8cf2a155ac8e0516b9580788c5a57263c5ac", // spring-expression-7.0.12.jar
            "9515099502f25beae577ccb1dc59cb52e98ad728679d5a403c63b6f735a7085a"); // spring-web-7.0.12.jar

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
            case SPRING + "web/filter/GenericFilterBean", SPRING + "web/filter/OncePerRequestFilter" ->
                    name.equals("<init>") && target.desc().equals("()V");
            case SPRING + "web/util/HtmlUtils" -> name.equals("htmlEscape");
            case "io/micrometer/observation/Observation" -> name.matches("error|start|stop");
            case "tools/jackson/databind/JsonNode" -> name.matches("asText|at|forEach|get|has|isArray|isEmpty|isNull|"
                    + "isObject|isTextual|isValueNode|iterator|properties|propertyNames|size|textValue|toString");
            case "tools/jackson/databind/ObjectMapper" -> name.equals("readTree");
            default -> false;
        };
    }
}
