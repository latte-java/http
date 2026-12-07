/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;

/**
 * A setting on a configuration object, for data-provider driven validation tests: the setter under test, the getter
 * that reads the value back, and a name that identifies the row in test output.
 *
 * @param <C> the configuration type
 * @param <T> the setting's value type
 */
public record ConfigurationSetting<C, T>(String name, BiConsumer<C, T> setter, Function<C, T> getter) {
  public Object get(C config) {
    return getter.apply(config);
  }

  @SuppressWarnings("unchecked")
  public void set(C config, Object value) {
    setter.accept(config, (T) value);
  }

  @Override
  public String toString() {
    return name;
  }
}
