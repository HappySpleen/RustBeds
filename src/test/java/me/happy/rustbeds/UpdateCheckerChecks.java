package me.happy.rustbeds;

import me.happy.rustbeds.utils.UpdateChecker;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Proxy;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Controls the HTTP completion order while Paper schedules result delivery. */
final class UpdateCheckerChecks {
    private static final String ENABLED = "update-checker.enabled";
    private static final String PROJECT = "update-checker.modrinth-project";
    private static final String NOTIFY_ADMINS = "update-checker.notify-admins";

    static void run(JavaPlugin probe, RustBeds plugin, Consumer<Throwable> finish) throws Exception {
        var projectOldFirst = new Scenario(plugin, "project-old-first");
        var projectNewFirst = new Scenario(plugin, "project-new-first");
        var disabledOldFirst = new Scenario(plugin, "disabled-old-first");
        var disabledNewFirst = new Scenario(plugin, "disabled-new-first");
        var shutdownPending = new Scenario(plugin, "shutdown-pending");
        var shutdownQueued = new Scenario(plugin, "shutdown-queued");

        projectOldFirst.startReplacement();
        projectNewFirst.startReplacement();
        disabledOldFirst.disable();
        disabledNewFirst.disable();
        disabledNewFirst.startReplacement();

        projectOldFirst.completeOld();
        projectNewFirst.completeNew();
        disabledOldFirst.completeOld();
        disabledNewFirst.completeNew();
        shutdownPending.checker.shutdown();
        shutdownPending.completeOld();
        shutdownQueued.completeOld();
        shutdownQueued.checker.shutdown();

        nextTick(probe, finish, () -> {
            projectOldFirst.expectNotice(null);
            projectNewFirst.expectNotice(projectNewFirst.newProject);
            disabledOldFirst.expectNotice(null);
            disabledNewFirst.expectNotice(disabledNewFirst.newProject);
            shutdownPending.expectNotice(null);
            shutdownQueued.expectNotice(null);
            shutdownPending.expectNoRestart();
            shutdownQueued.expectNoRestart();

            projectOldFirst.expectReplacementStillPending();
            disabledOldFirst.startReplacement();
            projectOldFirst.completeNew();
            projectNewFirst.completeOld();
            disabledOldFirst.completeNew();
            disabledNewFirst.completeOld();

            nextTick(probe, finish, () -> {
                for (Scenario scenario : List.of(projectOldFirst, projectNewFirst, disabledOldFirst, disabledNewFirst)) {
                    scenario.expectNotice(scenario.newProject);
                    scenario.disable();
                    scenario.expectNotice(null);
                }
                probe.getLogger().info("UPDATE_CHECKER_PROBE_PASSED");
                finish.accept(null);
            });
        });
    }

    private static void nextTick(JavaPlugin probe, Consumer<Throwable> finish, Runnable check) {
        Bukkit.getScheduler().runTask(probe, () -> {
            try {
                check.run();
            } catch (Exception | AssertionError failure) {
                finish.accept(failure);
            }
        });
    }

    private static final class Scenario {
        private final RustBeds plugin;
        private final String oldProject;
        private final String newProject;
        private final List<PendingRequest> requests = new ArrayList<>();
        private final UpdateChecker checker;

        private Scenario(RustBeds plugin, String name) throws Exception {
            this.plugin = plugin;
            oldProject = "old-" + name;
            newProject = "new-" + name;
            Function<HttpRequest, CompletableFuture<HttpResponse<String>>> transport = request -> {
                var pending = new PendingRequest(request);
                requests.add(pending);
                return pending;
            };
            // The production plugin and this probe are loaded in separate class loaders.
            var constructor = UpdateChecker.class.getDeclaredConstructor(RustBeds.class, Function.class);
            constructor.setAccessible(true);
            checker = constructor.newInstance(plugin, transport);
            withSettings(true, oldProject, checker::checkForUpdates);
            require(requests.size() == 1 && requests.getFirst().targets(oldProject), "startup checks " + oldProject);
        }

        private void disable() {
            int requestCount = requests.size();
            withSettings(false, newProject, checker::reload);
            require(requests.size() == requestCount, "disabled checks start no request for " + newProject);
        }

        private void startReplacement() {
            withSettings(true, newProject, checker::reload);
            require(requests.size() == 2 && requests.getLast().targets(newProject), "reload checks " + newProject);
        }

        private void expectReplacementStillPending() {
            withSettings(true, newProject, checker::checkForUpdates);
            require(requests.size() == 2, "the stale result preserves the pending replacement");
        }

        private void expectNoRestart() {
            withSettings(true, newProject, checker::reload);
            require(requests.size() == 1, "shutdown prevents restarting checks for " + newProject);
        }

        private void completeOld() {
            requests.getFirst().completeWithUpdate();
        }

        private void completeNew() {
            requests.getLast().completeWithUpdate();
        }

        private void expectNotice(String expectedProject) {
            var messages = new ArrayList<String>();
            Player admin = (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Player.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "hasPermission" -> true;
                        case "sendMessage" -> {
                            messages.add((String) args[0]);
                            yield null;
                        }
                        default -> throw new AssertionError("Unexpected player call " + method.getName());
                    });
            withSettings(true, newProject, () -> checker.onPlayerJoin(new PlayerJoinEvent(admin, (Component) null)));
            require(expectedProject == null ? messages.isEmpty()
                            : messages.size() == 2 && messages.getLast().contains("/plugin/" + expectedProject + "/"),
                    "expected notice for " + expectedProject + " in " + newProject + ", got " + messages);
        }

        private void withSettings(boolean enabled, String project, Runnable action) {
            var config = plugin.getConfig();
            Object previousEnabled = config.get(ENABLED);
            Object previousProject = config.get(PROJECT);
            Object previousNotify = config.get(NOTIFY_ADMINS);
            try {
                config.set(ENABLED, enabled);
                config.set(PROJECT, project);
                config.set(NOTIFY_ADMINS, true);
                action.run();
            } finally {
                config.set(ENABLED, previousEnabled);
                config.set(PROJECT, previousProject);
                config.set(NOTIFY_ADMINS, previousNotify);
            }
        }
    }

    private static final class PendingRequest extends CompletableFuture<HttpResponse<String>> {
        private final HttpRequest request;

        private PendingRequest(HttpRequest request) {
            this.request = request;
        }

        private boolean targets(String project) {
            return request.uri().getPath().equals("/v2/project/" + project + "/version");
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            // Model a reply that can still arrive after cancellation is requested.
            return false;
        }

        private void completeWithUpdate() {
            HttpResponse<?> response = (HttpResponse<?>) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { HttpResponse.class }, (proxy, method, args) -> switch (method.getName()) {
                        case "statusCode" -> 200;
                        case "body" -> """
                                [{"id":"release-id","name":"99.0.0","version_number":"99.0.0",
                                  "version_type":"release","date_published":"2026-12-04T00:00:00Z"}]
                                """;
                        default -> throw new AssertionError("Unexpected response call " + method.getName());
                    });
            @SuppressWarnings("unchecked")
            HttpResponse<String> update = (HttpResponse<String>) response;
            CompletableFuture.runAsync(() -> require(complete(update), "completed request " + request.uri())).join();
        }
    }
}
