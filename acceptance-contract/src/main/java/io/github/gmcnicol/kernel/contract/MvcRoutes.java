package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.HttpRouteContract.Registration;
import java.lang.reflect.Method;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import org.springframework.web.servlet.mvc.condition.MediaTypeExpression;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/** Expand the live mapping, not a second reading of the controller annotations. */
public final class MvcRoutes {
    private MvcRoutes() {}

    public static List<Registration> registrations(RequestMappingInfo mapping, Method handler) {
        var verbs = mapping.getMethodsCondition().getMethods();
        var paths = mapping.getPatternValues();
        var params = mapping.getParamsCondition().getExpressions();
        var consumes = mapping.getConsumesCondition();
        var produces = mapping.getProducesCondition().getExpressions();
        assertTrue(!verbs.isEmpty() && !paths.isEmpty() && params.size() <= 1 && produces.size() <= 1
                && mapping.getHeadersCondition().isEmpty() && mapping.getVersionCondition().isEmpty()
                && mapping.getCustomCondition() == null && (consumes.isEmpty() || consumes.isBodyRequired()),
                "SK006: unsupported MVC conditions");
        String parameter = "";
        if (!params.isEmpty()) {
            var expression = params.iterator().next();
            assertTrue(!expression.isNegated() && expression.getValue() == null
                    && expression.getName().matches("[A-Za-z0-9_.-]+"), "SK006: unsupported MVC parameter");
            parameter = ";p=" + expression.getName();
        }
        String response = produces.isEmpty() ? "" : ";r=" + media(produces.iterator().next());
        var inputs = consumes.isEmpty() ? List.of("") : consumes.getExpressions().stream().map(e -> ";c=" + media(e)).toList();
        var result = new ArrayList<Registration>();
        for (var verb : verbs) for (String path : paths) for (String input : inputs) {
            String conditions = parameter + input + response;
            result.add(new Registration(verb.name(), path, handler, conditions.isEmpty() ? "" : ";mvc1" + conditions));
        }
        return result;
    }

    private static String media(MediaTypeExpression expression) {
        var type = expression.getMediaType().toString();
        assertTrue(!expression.isNegated() && type.matches("[a-z0-9.+-]+/[a-z0-9.+-]+"), "SK006: unsupported MVC media");
        return type;
    }

    static void checkRequest(Registration route, HttpRequest request) {
        for (String part : route.conditions().split(";")) {
            if (part.startsWith("c=")) {
                var types = request.headers().allValues("Content-Type");
                assertTrue(types.size() == 1 && types.getFirst().split(";", 2)[0].equalsIgnoreCase(part.substring(2)),
                        "SK009: wrong request media");
            }
            if (part.startsWith("p=")) {
                var query = request.uri().getRawQuery();
                assertTrue(query != null && java.util.Arrays.stream(query.split("&"))
                        .anyMatch(value -> value.split("=", 2)[0].equals(part.substring(2))), "SK009: missing request parameter");
            }
        }
    }
}
