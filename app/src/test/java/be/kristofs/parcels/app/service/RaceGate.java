package be.kristofs.parcels.app.service;

import be.kristofs.parcels.adapters.persistence.DatasetLock;
import be.kristofs.parcels.adapters.persistence.OverlapQuery;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Test-only pause points around the real beans, so production code carries no test hooks: {@link
 * #beforeLock} runs inside the write transaction just before {@code DatasetLock.lock}, {@link
 * #afterOverlapQuery} just after {@code OverlapQuery.conflicts} returned. Both beans are already
 * transactional proxies when this post-processor sees them; the advice goes in front of the chain.
 */
class RaceGate implements BeanPostProcessor {

  volatile Runnable beforeLock = () -> {};
  volatile Runnable afterOverlapQuery = () -> {};

  void reset() {
    beforeLock = () -> {};
    afterOverlapQuery = () -> {};
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (bean instanceof DatasetLock) {
      advised(bean, beanName)
          .addAdvice(
              0,
              (MethodInterceptor)
                  invocation -> {
                    if (invocation.getMethod().getName().equals("lock")) {
                      beforeLock.run();
                    }
                    return invocation.proceed();
                  });
    } else if (bean instanceof OverlapQuery) {
      advised(bean, beanName)
          .addAdvice(
              0,
              (MethodInterceptor)
                  invocation -> {
                    Object result = invocation.proceed();
                    if (invocation.getMethod().getName().equals("conflicts")) {
                      afterOverlapQuery.run();
                    }
                    return result;
                  });
    }
    return bean;
  }

  private static Advised advised(Object bean, String beanName) {
    if (bean instanceof Advised advised && !advised.isFrozen()) {
      return advised;
    }
    throw new IllegalStateException(beanName + " is not an open AOP proxy; cannot add the gate");
  }
}
