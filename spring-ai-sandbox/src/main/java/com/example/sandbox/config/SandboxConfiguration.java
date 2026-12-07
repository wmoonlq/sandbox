package com.example.sandbox.config;

import io.agentscope.runtime.sandbox.manager.ManagerConfig;
import io.agentscope.runtime.sandbox.manager.SandboxService;
import io.agentscope.runtime.sandbox.manager.model.container.PortRange;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the AgentScope backed {@link SandboxService}.
 *
 * <p>
 * {@code SandboxService#start()} only connects the Docker client, it does not pull
 * images or create containers, so a stopped Docker daemon does not break startup.
 * The first tool call is what materialises the sandbox container.</p>
 */
@Configuration
@EnableConfigurationProperties(SandboxProperties.class)
public class SandboxConfiguration {

    @Bean
    public DockerEndpointStarter dockerEndpointStarter(SandboxProperties properties) {
        return DockerEndpointStarter.create(properties);
    }

    @Bean(initMethod = "start", destroyMethod = "cleanupAllSandboxes")
    public SandboxService sandboxService(SandboxProperties properties, DockerEndpointStarter dockerEndpointStarter) {
        ManagerConfig managerConfig = ManagerConfig.builder()
                .containerPrefixKey(properties.getContainerPrefix())
                .portRange(new PortRange(properties.getPortRangeStart(), properties.getPortRangeEnd()))
                .clientStarter(dockerEndpointStarter)
                .build();
        return new SandboxService(managerConfig);
    }
}
