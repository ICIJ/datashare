package org.icij.datashare.mode;

import net.codestory.http.annotations.AnnotationHelper;
import net.codestory.http.routes.Routes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Extensions may override or shadow core routes on purpose, so it is allowed, but never silently:
 * core resource classes are recorded while they are added, then each extension route that matches
 * the same URLs as a core route is logged.
 */
public class RouteOverlapDetector {
    private static final Logger logger = LoggerFactory.getLogger(RouteOverlapDetector.class);

    private record Route(String httpMethod, String pattern, Class<?> resource) {}

    private final List<Route> coreRoutes = new ArrayList<>();

    /** @return routes recording every resource class added through it, before delegating */
    public Routes record(Routes delegate) {
        return (Routes) Proxy.newProxyInstance(Routes.class.getClassLoader(), new Class<?>[] {Routes.class},
                                               (proxy, method, args) -> {
                                                   if ("add".equals(method.getName()) && args != null &&
                                                       args[args.length - 1] instanceof Class<?> resource) {
                                                       String prefix = args.length == 2 ? (String) args[0] : "";
                                                       parse(prefix, resource, coreRoutes);
                                                   }
                                                   try {
                                                       Object result = method.invoke(delegate, args);
                                                       return result == delegate ? proxy : result;
                                                   } catch (InvocationTargetException e) {
                                                       throw e.getCause();
                                                   }
                                               });
    }

    public void warnOverlaps(Class<?> extensionResource) {
        List<Route> extensionRoutes = new ArrayList<>();
        parse("", extensionResource, extensionRoutes);
        for (Route extension : extensionRoutes) {
            for (Route core : coreRoutes) {
                if (extension.httpMethod.equals(core.httpMethod) && overlaps(extension.pattern, core.pattern)) {
                    logger.warn(
                            "extension route {} {} ({}) overlaps core route {} ({}): the extension wins on an exact " +
                            "match, otherwise the route with fewer parameters", extension.httpMethod, extension.pattern,
                            extension.resource.getName(), core.pattern, core.resource.getName());
                }
            }
        }
    }

    /** Same segment count, and each segment pair is equal or one of them is a parameter. Query strings are ignored. */
    static boolean overlaps(String pattern, String otherPattern) {
        String[] segments = segments(pattern);
        String[] otherSegments = segments(otherPattern);
        if (segments.length != otherSegments.length) {
            return false;
        }
        for (int i = 0; i < segments.length; i++) {
            if (!segments[i].equals(otherSegments[i]) && !segments[i].startsWith(":") &&
                !otherSegments[i].startsWith(":")) {
                return false;
            }
        }
        return true;
    }

    private static String[] segments(String pattern) {
        return Arrays.stream(pattern.split("\\?", 2)[0].split("/")).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static void parse(String prefix, Class<?> resource, List<Route> into) {
        AnnotationHelper.parseAnnotations(prefix, resource,
                                          (httpMethod, uri, method) -> into.add(new Route(httpMethod, uri, resource)));
    }
}
