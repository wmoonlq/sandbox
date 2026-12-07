package com.example.sandbox.config;

import java.net.URI;

import io.agentscope.runtime.sandbox.manager.client.container.BaseClient;
import io.agentscope.runtime.sandbox.manager.client.container.BaseClientStarter;
import io.agentscope.runtime.sandbox.manager.client.container.docker.DockerClient;
import io.agentscope.runtime.sandbox.manager.client.container.docker.DockerClientStarter;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerClientType;
import io.agentscope.runtime.sandbox.manager.utils.PortManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Docker client starter that understands named pipes and unix sockets.
 *
 * <p>
 * AgentScope's stock {@link DockerClientStarter} can only build {@code tcp://host:port}.
 * docker-java 3.7 itself supports {@code npipe://} (Windows) and {@code unix://}
 * through {@code docker-java-transport}, so we hand it the raw endpoint instead:
 * {@link DockerClient} with a {@code null} config falls back to docker-java's
 * {@code DefaultDockerClientConfig}, which reads the {@code DOCKER_HOST} system
 * property.</p>
 *
 * <p>Supported {@code app.sandbox.docker-uri} values:</p>
 * <ul>
 * <li>{@code npipe:////./pipe/dockerDesktopLinuxEngine} (Windows Docker Desktop)</li>
 * <li>{@code unix:///var/run/docker.sock} (Linux / WSL)</li>
 * <li>{@code tcp://192.168.150.101:2375} (remote Docker daemon)</li>
 * <li>empty → auto detect: npipe on Windows, unix socket elsewhere</li>
 * </ul>
 */
public class DockerEndpointStarter extends BaseClientStarter {

    private static final Logger log = LoggerFactory.getLogger(DockerEndpointStarter.class);

    private final String dockerUri;

    private final DockerClientStarter tcpStarter;

    private volatile DockerClient client;

    private DockerEndpointStarter(String dockerUri, DockerClientStarter tcpStarter) {
        super(ContainerClientType.DOCKER);
        this.dockerUri = dockerUri;
        this.tcpStarter = tcpStarter;
    }

    public static DockerEndpointStarter create(SandboxProperties properties) {
        String uri = resolve(properties.getDockerUri());
        if (uri.startsWith("tcp://")) {
            URI parsed = URI.create(uri);
            int port = parsed.getPort() > 0 ? parsed.getPort() : 2375;
            log.info("Sandbox will use DOCKER over TCP: {}:{}", parsed.getHost(), port);
            return new DockerEndpointStarter(uri,
                    DockerClientStarter.builder().host(parsed.getHost()).port(port).build());
        }
        // npipe / unix: let docker-java's DefaultDockerClientConfig pick it up.
        System.setProperty("DOCKER_HOST", uri);
        log.info("Sandbox will use DOCKER_HOST={}", uri);
        return new DockerEndpointStarter(uri, null);
    }

    private static String resolve(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return windows ? "npipe:////./pipe/dockerDesktopLinuxEngine" : "unix:///var/run/docker.sock";
    }

    @Override
    public BaseClient startClient(PortManager portManager) {
        DockerClient dockerClient = tcpStarter != null
                ? new DockerClient(tcpStarter, portManager)
                : new DockerClient(null, portManager);
        boolean connected = dockerClient.connect();
        this.client = dockerClient;
        log.info("Docker endpoint {} -> connected={}", dockerUri, connected);
        return dockerClient;
    }

    public String getDockerUri() {
        return dockerUri;
    }

    public boolean isConnected() {
        DockerClient current = this.client;
        return current != null && current.isConnected();
    }
}
