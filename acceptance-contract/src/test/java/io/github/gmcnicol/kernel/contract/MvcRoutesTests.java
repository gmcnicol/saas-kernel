package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.web.bind.annotation.RequestMethod.*;

import io.github.gmcnicol.kernel.contract.HttpRouteContract.Registration;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

class MvcRoutesTests {
    void page() {}
    void fragment() {}

    @Test void eachLiveConditionAndHandlerMustMatchTheReview() throws Exception {
        var page = MvcRoutes.registrations(RequestMappingInfo.paths("/items").methods(GET).build(),
                getClass().getDeclaredMethod("page")).getFirst();
        var fragment = MvcRoutes.registrations(RequestMappingInfo.paths("/items").methods(GET).params("fragment").build(),
                getClass().getDeclaredMethod("fragment")).getFirst();
        String owner = " " + getClass().getName();
        var reviewed = List.of("GET /items" + owner + ".page", "GET /items;mvc1;p=fragment" + owner + ".fragment");
        StorageReview.storageOnly(reviewed, List.of(page, fragment));
        for (var registrations : List.of(List.of(page), List.of(page, page),
                List.of(page, new Registration("GET", "/items", fragment.handler(), ";mvc1;p=other")),
                List.of(page, new Registration("GET", "/items", page.handler(), fragment.conditions())))) {
            assertThrows(AssertionError.class, () -> StorageReview.storageOnly(reviewed, registrations));
        }
        var request = HttpRequest.newBuilder(URI.create("http://localhost/items"));
        assertThrows(AssertionError.class, () -> MvcRoutes.checkRequest(fragment, request.build()));
        MvcRoutes.checkRequest(fragment, request.uri(URI.create("http://localhost/items?fragment")).build());
    }

    @Test void expandEveryMethodPathAndConsumedMediaType() throws Exception {
        var mapping = RequestMappingInfo.paths("/items", "/other").methods(POST, PUT)
                .consumes("text/plain", "application/json").build();
        var routes = MvcRoutes.registrations(mapping, getClass().getDeclaredMethod("page"));
        assertEquals(Set.of("POST /items;mvc1;c=text/plain", "POST /items;mvc1;c=application/json",
                "POST /other;mvc1;c=text/plain", "POST /other;mvc1;c=application/json",
                "PUT /items;mvc1;c=text/plain", "PUT /items;mvc1;c=application/json",
                "PUT /other;mvc1;c=text/plain", "PUT /other;mvc1;c=application/json"),
                routes.stream().map(Registration::key).collect(Collectors.toSet()));
        var request = HttpRequest.newBuilder(URI.create("http://localhost/items"))
                .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("test")).build();
        for (var route : routes) {
            if (route.key().endsWith("text/plain")) MvcRoutes.checkRequest(route, request);
            else assertThrows(AssertionError.class, () -> MvcRoutes.checkRequest(route, request));
        }
    }
}
