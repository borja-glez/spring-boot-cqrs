package com.borjaglez.cqrs.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.aop.scope.ScopedProxyUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanDefinitionHolder;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.support.GenericApplicationContext;

import com.borjaglez.cqrs.fixtures.scan.command.ScannedCommandHandler;

class DeferredHandlerScanTest {

  @Test
  void onlyHandlersCreatedOnStartupBecomeDependenciesOfTheMarker() {
    try (GenericApplicationContext context = new GenericApplicationContext()) {
      DefaultListableBeanFactory factory = context.getDefaultListableBeanFactory();
      DeferredHandlerScan.register(
          factory,
          registry -> {
            registry.registerBeanDefinition(
                "eager", new RootBeanDefinition(ScannedCommandHandler.class));
            RootBeanDefinition lazy = new RootBeanDefinition(ScannedCommandHandler.class);
            lazy.setLazyInit(true);
            registry.registerBeanDefinition("lazy", lazy);
            RootBeanDefinition prototype = new RootBeanDefinition(ScannedCommandHandler.class);
            prototype.setScope(BeanDefinition.SCOPE_PROTOTYPE);
            registry.registerBeanDefinition("prototype", prototype);
            BeanDefinitionHolder proxy =
                ScopedProxyUtils.createScopedProxy(
                    new BeanDefinitionHolder(prototype.cloneBeanDefinition(), "proxy"),
                    registry,
                    true);
            registry.registerBeanDefinition("proxy", proxy.getBeanDefinition());
            return Set.of("eager", "lazy", "prototype", "proxy");
          });
      context.refresh();

      String[] markers = context.getBeanNamesForType(DeferredHandlerScan.ScannedHandlers.class);
      assertThat(markers).hasSize(1);
      AbstractBeanDefinition marker =
          (AbstractBeanDefinition) factory.getBeanDefinition(markers[0]);
      assertThat(marker.getLazyInit()).isFalse();
      assertThat(marker.getDependsOn()).containsExactly("eager");
      assertThat(factory.containsSingleton("lazy")).isFalse();
    }
  }
}
