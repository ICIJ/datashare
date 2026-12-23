package org.icij.datashare.mode;

import net.codestory.http.annotations.AnnotationHelper;
import net.codestory.http.routes.Routes;
import net.codestory.http.routes.UriParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.icij.datashare.policies.Policy;
import org.icij.datashare.policies.TaskPolicy;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import static java.util.stream.Collectors.joining;
import static net.codestory.http.constants.Methods.GET;
import static net.codestory.http.constants.Methods.HEAD;

/**
 * Extensions may override or shadow core routes on purpose, so it is allowed, but never silently:
 * core resources and bound folders are recorded while they are added, then each extension route that matches
 * the same URLs as core routes or a bound folder is logged once.
 * <p>
 * Not recorded: lambda routes ({@code get(uri, ...)}, {@code post(uri, ...)}...) and {@code url(...)}.
 * Core routes are all resources today. The front-end files of {@code app/} are not checked either, and a filter may
 * answer before any route, like StatusCidrFilter on {@code /api/status}: the logged outcome does not apply then.
 */
public class RouteOverlapDetector {
    private static final Logger logger = LoggerFactory.getLogger(RouteOverlapDetector.class);

    private record Route(String httpMethod, String pattern, Class<?> resource, Method method) {
        String describe() {
            return httpMethod + " " + pattern + " (" + resource.getName() + ")";
        }

        /** Same lookup as fluent-http's MethodAnnotationsFactory: on the method, then on its class. */
        boolean hasAccessPolicy() {
            return Stream.of(Policy.class, TaskPolicy.class).anyMatch(policy -> method.isAnnotationPresent(policy) ||
                                                                                method.getDeclaringClass()
                                                                                      .isAnnotationPresent(policy));
        }
    }

    private final List<Route> coreRoutes = new ArrayList<>();
    private final List<String> boundFolders = new ArrayList<>();

    /** @return routes recording every resource added and every folder bound through it, once the delegate accepted it */
    public Routes record(Routes delegate) {
        return (Routes) Proxy.newProxyInstance(Routes.class.getClassLoader(), new Class<?>[] {Routes.class},
                                               (proxy, method, args) -> {
                                                   try {
                                                       Object result = method.invoke(delegate, args);
                                                       recordCall(method, args);
                                                       return result == delegate ? proxy : result;
                                                   } catch (InvocationTargetException e) {
                                                       throw e.getCause();
                                                   }
                                               });
    }

    public void warnOverlaps(Class<?> extensionResource) {
        for (Route extension : parse("", extensionResource)) {
            warnCoreOverlaps(extension);
            warnHiddenFolders(extension);
        }
    }

    /** Builds a URL from both patterns, taking literals over parameters, and asks fluent-http if both match it. */
    static boolean overlaps(String pattern, String otherPattern) {
        String[] segments = segments(pattern);
        String[] otherSegments = segments(otherPattern);
        String[] longer = segments.length >= otherSegments.length ? segments : otherSegments;
        String[] shorter = longer == segments ? otherSegments : segments;
        List<String> url = new ArrayList<>();
        for (int i = 0; i < longer.length; i++) {
            String segment = longer[i].startsWith(":") && i < shorter.length ? shorter[i] : longer[i];
            url.add(segment.startsWith(":") ? "x" : segment);
        }
        String commonUrl = String.join("/", url);
        return new UriParser(pattern).matches(commonUrl) && new UriParser(otherPattern).matches(commonUrl);
    }

    private void recordCall(Method method, Object[] args) {
        if ("add".equals(method.getName())) {
            Object last = args[args.length - 1];
            Class<?> resource = last instanceof Class<?> c ? c : last.getClass();
            coreRoutes.addAll(parse(args.length == 2 ? (String) args[0] : "", resource));
        } else if ("bind".equals(method.getName())) {
            boundFolders.add((String) args[0]);
        }
    }

    private void warnCoreOverlaps(Route extension) {
        String overlappedCoreRoutes = coreRoutes.stream()
                                                .filter(core -> sameMethod(extension.httpMethod, core.httpMethod) &&
                                                                overlaps(extension.pattern, core.pattern))
                                                .map(core -> outcome(extension, core) + " core route " +
                                                             core.describe() +
                                                             (core.hasAccessPolicy() && !extension.hasAccessPolicy() ?
                                                              " whose access policy it lacks" : ""))
                                                .collect(joining(", "));
        if (!overlappedCoreRoutes.isEmpty()) {
            logger.warn("extension route {} {}", extension.describe(), overlappedCoreRoutes);
        }
    }

    /** static files are only served for GET/HEAD, after every resource route */
    private void warnHiddenFolders(Route extension) {
        if (isGetOrHead(extension.httpMethod)) {
            boundFolders.stream().filter(folder -> overlaps(extension.pattern, folder + "/:rest:")).forEach(
                    folder -> logger.warn("extension route {} hides the files it matches under {}",
                                          extension.describe(), folder));
        }
    }

    /**
     * fluent-http keeps the last route added for the same method and pattern, otherwise it sorts them with UriParser.
     * A GET and a HEAD route only compete for HEAD requests: the HEAD route never answers a GET request.
     */
    private static String outcome(Route extension, Route core) {
        if (!extension.httpMethod.equals(core.httpMethod)) {
            return "on HEAD requests " + order(extension, core);
        }
        return extension.pattern.equals(core.pattern) ? "replaces" : order(extension, core);
    }

    private static String order(Route extension, Route core) {
        int order = new UriParser(extension.pattern).compareTo(new UriParser(core.pattern));
        return order < 0 ? "shadows" : order > 0 ? "is shadowed by" : "may shadow or be shadowed by (undefined order)";
    }

    /** A GET route also answers HEAD requests. */
    private static boolean sameMethod(String method, String otherMethod) {
        return method.equals(otherMethod) || isGetOrHead(method) && isGetOrHead(otherMethod);
    }

    private static boolean isGetOrHead(String method) {
        return GET.equals(method) || HEAD.equals(method);
    }

    /** Like fluent-http's UriParser: empty segments are kept, so {@code /a/} and {@code /a} differ. */
    private static String[] segments(String pattern) {
        return pattern.split("\\?", 2)[0].split("/", -1);
    }

    private static List<Route> parse(String prefix, Class<?> resource) {
        List<Route> routes = new ArrayList<>();
        AnnotationHelper.parseAnnotations(prefix, resource, (httpMethod, uri, method) -> routes.add(
                new Route(httpMethod, uri, resource, method)));
        return routes;
    }
}
