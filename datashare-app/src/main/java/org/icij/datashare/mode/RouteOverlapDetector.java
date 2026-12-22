package org.icij.datashare.mode;

import net.codestory.http.annotations.AnnotationHelper;
import net.codestory.http.routes.Routes;
import net.codestory.http.routes.UriParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Extensions may override or shadow core routes on purpose, so it is allowed, but never silently:
 * core resources and bound folders are recorded while they are added, then each extension route that matches
 * the same URLs as a core route or a bound folder is logged.
 * <p>
 * Not recorded: lambda routes ({@code get(uri, ...)}, {@code post(uri, ...)}...), {@code url(...)} and
 * {@code include(...)}. Core routes are all resources today.
 */
public class RouteOverlapDetector {
    private static final Logger logger = LoggerFactory.getLogger(RouteOverlapDetector.class);

    private record Route(String httpMethod, String pattern, Class<?> resource) {}

    private final List<Route> coreRoutes = new ArrayList<>();
    private final List<String> boundFolders = new ArrayList<>();

    /** @return routes recording every resource class added through it, before delegating */
    public Routes record(Routes delegate) {
        return (Routes) Proxy.newProxyInstance(Routes.class.getClassLoader(), new Class<?>[] {Routes.class},
                                               (proxy, method, args) -> {
                                                   if ("add".equals(method.getName()) && args != null) {
                                                       Object last = args[args.length - 1];
                                                       Class<?> resource =
                                                               last instanceof Class<?> c ? c : last.getClass();
                                                       String prefix = args.length == 2 ? (String) args[0] : "";
                                                       parse(prefix, resource, coreRoutes);
                                                   } else if ("bind".equals(method.getName())) {
                                                       boundFolders.add((String) args[0]);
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
                if (sameMethod(extension.httpMethod, core.httpMethod) && overlaps(extension.pattern, core.pattern)) {
                    logger.warn("extension route {} {} ({}) {} core route {} {} ({})", extension.httpMethod,
                                extension.pattern, extension.resource.getName(), outcome(extension, core),
                                core.httpMethod, core.pattern, core.resource.getName());
                }
            }
            // static files are only served for GET/HEAD, after every resource route
            if (extension.httpMethod.equals("GET") || extension.httpMethod.equals("HEAD")) {
                for (String folder : boundFolders) {
                    if (overlaps(extension.pattern, folder + "/:rest:")) {
                        logger.warn("extension route {} {} ({}) hides the files served under {}", extension.httpMethod,
                                    extension.pattern, extension.resource.getName(), folder);
                    }
                }
            }
        }
    }

    /**
     * Each common segment pair is equal or one of them is a parameter, and the lengths are equal unless the shorter
     * pattern ends with a greedy parameter ({@code :path:}), which matches the remaining segments. Query strings are ignored.
     */
    static boolean overlaps(String pattern, String otherPattern) {
        String[] segments = segments(pattern);
        String[] otherSegments = segments(otherPattern);
        String[] shorter = segments.length <= otherSegments.length ? segments : otherSegments;
        if (segments.length != otherSegments.length && !(shorter.length > 0 && isGreedy(shorter[shorter.length - 1]))) {
            return false;
        }
        for (int i = 0; i < shorter.length; i++) {
            if (!segments[i].equals(otherSegments[i]) && !segments[i].startsWith(":") &&
                !otherSegments[i].startsWith(":")) {
                return false;
            }
        }
        return true;
    }

    /** fluent-http keeps the last route added for the same method and pattern, otherwise it sorts them with UriParser. */
    private static String outcome(Route extension, Route core) {
        if (extension.httpMethod.equals(core.httpMethod) && extension.pattern.equals(core.pattern)) {
            return "replaces";
        }
        int order = new UriParser(extension.pattern).compareTo(new UriParser(core.pattern));
        return order < 0 ? "shadows" : order > 0 ? "is shadowed by" : "may shadow or be shadowed by (undefined order)";
    }

    /** A GET route also answers HEAD requests. */
    private static boolean sameMethod(String method, String otherMethod) {
        return method.equals(otherMethod) || Set.of(method, otherMethod).equals(Set.of("GET", "HEAD"));
    }

    private static boolean isGreedy(String segment) {
        return segment.length() > 2 && segment.startsWith(":") && segment.endsWith(":");
    }

    private static String[] segments(String pattern) {
        return Arrays.stream(pattern.split("\\?", 2)[0].split("/")).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static void parse(String prefix, Class<?> resource, List<Route> into) {
        AnnotationHelper.parseAnnotations(prefix, resource,
                                          (httpMethod, uri, method) -> into.add(new Route(httpMethod, uri, resource)));
    }
}
