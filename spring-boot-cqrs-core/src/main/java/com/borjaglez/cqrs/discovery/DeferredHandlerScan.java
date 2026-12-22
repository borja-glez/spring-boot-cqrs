package com.borjaglez.cqrs.discovery;

import java.util.Set;
import java.util.function.Function;

import org.springframework.beans.factory.aot.BeanRegistrationAotProcessor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionReaderUtils;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;

/**
 * Runs a handler scan after all configuration classes have been processed, so that even a
 * {@code @Bean} method in a later configuration can supply a handler.
 */
public final class DeferredHandlerScan implements BeanDefinitionRegistryPostProcessor {

  private final Function<BeanDefinitionRegistry, Set<String>> scan;
  private final String markerName;

  private DeferredHandlerScan(
      Function<BeanDefinitionRegistry, Set<String>> scan, String markerName) {
    this.scan = scan;
    this.markerName = markerName;
  }

  /**
   * Schedules a scan returning the names of the handlers it registered. Each import gets its own
   * scan and marker, so several {@link EnableCqrsHandlers} declarations can coexist.
   */
  public static void register(
      BeanDefinitionRegistry registry, Function<BeanDefinitionRegistry, Set<String>> scan) {
    RootBeanDefinition marker = new RootBeanDefinition(ScannedHandlers.class);
    marker.setRole(BeanDefinition.ROLE_INFRASTRUCTURE);
    // Discover the handlers on startup even with lazy initialization.
    marker.setLazyInit(false);
    String markerName = BeanDefinitionReaderUtils.registerWithGeneratedName(marker, registry);

    RootBeanDefinition processor =
        new RootBeanDefinition(
            DeferredHandlerScan.class, () -> new DeferredHandlerScan(scan, markerName));
    processor.setRole(BeanDefinition.ROLE_INFRASTRUCTURE);
    // The code generated ahead of time registers the handlers found at build time.
    processor.setAttribute(BeanRegistrationAotProcessor.IGNORE_REGISTRATION_ATTRIBUTE, true);
    BeanDefinitionReaderUtils.registerWithGeneratedName(processor, registry);
  }

  @Override
  public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
    String[] createdOnStartup =
        scan.apply(registry).stream()
            .filter(handler -> isCreatedOnStartup(registry.getBeanDefinition(handler)))
            .toArray(String[]::new);
    registry.getBeanDefinition(markerName).setDependsOn(createdOnStartup);
  }

  private static boolean isCreatedOnStartup(BeanDefinition definition) {
    // A scoped proxy is a singleton but its target is created on first use.
    return definition.isSingleton()
        && !definition.isLazyInit()
        && definition.getOriginatingBeanDefinition() == null;
  }

  /**
   * Keeps the handlers at the importing configuration's place in the bean creation order, before
   * later beans that read the registries, such as the RabbitMQ declarations.
   */
  static final class ScannedHandlers {}
}
