/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 * 
 *   http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.uima.cas.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.entry;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.apache.uima.UIMAFramework;
import org.apache.uima.cas.CAS;
import org.apache.uima.jcas.cas.TOP;
import org.apache.uima.jcas.tcas.Annotation;
import org.apache.uima.spi.SpiSentence;
import org.apache.uima.spi.SpiToken;
import org.apache.uima.util.CasCreationUtils;
import org.assertj.core.api.AbstractBooleanAssert;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FSClassRegistryTest {

  @BeforeEach
  void setup() {
    System.setProperty(FSClassRegistry.RECORD_JCAS_CLASSLOADERS, "true");

    // Calls to FSClassRegistry will fail unless the static initializer block in TypeSystemImpl
    // has previously been triggered! During normal UIMA operations, this should not happen,
    // in particular because FSClassRegistry is not really part of the public UIMA API -
    // but in the minimal setup here, we need to make sure TypeSystemImpl has been initialized
    // first.
    new TypeSystemImpl();
  }

  @Test
  void thatCreatingResourceManagersWithExtensionClassloaderDoesNotFillUpCache() throws Exception {
    for (int i = 0; i < 5; i++) {
      var resMgr = UIMAFramework.newDefaultResourceManager();
      resMgr.setExtensionClassLoader(getClass().getClassLoader(), true);

      var jcas = CasCreationUtils.createCas(null, null, null, resMgr).getJCas();

      var cl = jcas.getCasImpl().getJCasClassLoader();
      assertThat(cl.getResource(FSClassRegistryTest.class.getName().replace(".", "/") + ".class")) //
              .isNotNull();

      assertClassLoaderRegistered(cl,
              "Class loader owned by our ResourceManager should be registered after CAS creation")
              .isTrue();

      resMgr.destroy();

      assertClassLoaderRegistered(cl,
              "Class loader owned by our ResourceManager should be unregistered after destroy")
              .isFalse();
    }
  }

  @Test
  void thatCreatingResourceManagersWithExtensionPathDoesNotFillUpCache() throws Exception {
    for (int i = 0; i < 5; i++) {
      var resMgr = UIMAFramework.newDefaultResourceManager();
      resMgr.setExtensionClassPath("src/test/java", true);
      var jcas = CasCreationUtils.createCas(null, null, null, resMgr).getJCas();

      var cl = jcas.getCasImpl().getJCasClassLoader();
      assertThat(cl.getResource(FSClassRegistryTest.class.getName().replace(".", "/") + ".java")) //
              .isNotNull();

      assertClassLoaderRegistered(cl,
              "Class loader owned by our ResourceManager should be registered after CAS creation")
              .isTrue();

      resMgr.destroy();

      assertClassLoaderRegistered(cl,
              "Class loader owned by our ResourceManager should be unregistered after destroy")
              .isFalse();
    }
  }

  @Test
  void thatJCasClassesCanBeLoadedThroughSPI() throws Exception {
    var jcasClasses = FSClassRegistry.loadJCasClassesFromSPI(getClass().getClassLoader());

    assertThat(jcasClasses).containsOnly( //
            entry(SpiToken.class.getName(), SpiToken.class), //
            entry(SpiSentence.class.getName(), SpiSentence.class));
  }

  /**
   * Committing a type system for a class loader adds JCas class infos to a map that is shared by
   * all type systems using that class loader. Computing the generators of another type system
   * reads that map. If the read is not synchronized with the write, it may miss entries while the
   * map is resized and fail with a {@link NullPointerException}. See
   * https://github.com/apache/uima-uimaj/issues/473.
   * <p>
   * The test commits two type systems for the same fresh class loader at the same time:
   * <ul>
   * <li>The reader type system has a deep chain of types without JCas classes. Computing its
   * generators walks up the chain to {@code uima.cas.TOP} for every type, so it reads the map many
   * times and for a comparably long time.</li>
   * <li>The writer type system has types whose JCas classes are on the test class path. Loading
   * them adds entries to the map and makes it grow past its capacity.</li>
   * </ul>
   * The writer is started once the reader has begun looking up JCas classes for its types, so the
   * writer adds its JCas classes while the reader is still busy with its type system. As the race
   * is timing-dependent, this is repeated with a new class loader several times. Without
   * synchronization, it typically fails within the first 25 attempts.
   */
  @Test
  void thatConcurrentlyCommittingTypeSystemsForTheSameClassLoaderDoesNotFail() throws Exception {
    var executor = Executors.newFixedThreadPool(2);
    try {
      for (var i = 0; i < 100; i++) {
        var readerStarted = new CountDownLatch(1);
        var classLoader = new SignallingClassLoader(getClass().getClassLoader(),
                READER_TYPE_PREFIX + 0, readerStarted);

        var reader = executor.submit(() -> readerTypeSystem().commit(classLoader));
        var writer = executor.submit(() -> {
          readerStarted.await();
          return writerTypeSystem().commit(classLoader);
        });

        assertThatCode(reader::get).as("Reader in attempt %d", i).doesNotThrowAnyException();
        assertThatCode(writer::get).as("Writer in attempt %d", i).doesNotThrowAnyException();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  private static final String READER_TYPE_PREFIX = "org.apache.uima.cas.impl.test.Deep";

  private static final int READER_TYPE_CHAIN_LENGTH = 1000;

  private static TypeSystemImpl readerTypeSystem() {
    var ts = new TypeSystemImpl();
    var superType = ts.getTopType();
    for (var i = 0; i < READER_TYPE_CHAIN_LENGTH; i++) {
      superType = ts.addType(READER_TYPE_PREFIX + i, superType);
    }
    return ts;
  }

  /**
   * JCas classes on the test class path. Together with the built-in JCas classes, these are enough
   * to make the map of JCas class infos for a class loader grow past its initial capacity.
   */
  private static final List<Class<? extends TOP>> WRITER_JCAS_CLASSES = List.of( //
          aa.AbstractType.class, //
          aa.ConcreteType.class, //
          aa.MissingFeatureInCas.class, //
          aa.MissingInCas.class, //
          aa.Root.class, //
          aa.T.class, //
          org.apache.lang.LanguagePair.class, //
          org.apache.uima.cas.test.CrossAnnotation.class, //
          org.apache.uima.cas.test.EnrichedEntity.class, //
          org.apache.uima.cas.test.FeatureMap.class, //
          org.apache.uima.cas.test.FeatureRecord.class, //
          org.apache.uima.cas.test.Level_6.class, //
          org.apache.uima.cas.test.Sentence.class, //
          org.apache.uima.cas.test.StringSubtypeAnnotation.class, //
          org.apache.uima.cas.test.Token.class, //
          org.apache.uima.spi.SpiSentence.class, //
          org.apache.uima.spi.SpiToken.class, //
          org.apache.uima.testTypeSystem_arrays.OfShorts.class, //
          org.apache.uima.testTypeSystem_arrays.OfStrings.class, //
          sofa.test.CrossAnnotation.class, //
          x.y.z.EndOfSentence.class, //
          x.y.z.Sentence.class, //
          x.y.z.Separator.class, //
          x.y.z.Token.class, //
          x.y.z.Word.class);

  private static TypeSystemImpl writerTypeSystem() {
    var ts = new TypeSystemImpl();
    for (var jcasClass : WRITER_JCAS_CLASSES) {
      addTypeForJCasClass(ts, jcasClass);
    }
    return ts;
  }

  /**
   * Adds a type named after the given JCas class and types for its super classes, unless they
   * already exist.
   */
  private static TypeImpl addTypeForJCasClass(TypeSystemImpl aTs, Class<?> aJCasClass) {
    if (aJCasClass == TOP.class) {
      return aTs.getTopType();
    }

    if (aJCasClass == Annotation.class) {
      return aTs.getType(CAS.TYPE_NAME_ANNOTATION);
    }

    var type = aTs.getType(aJCasClass.getName());
    if (type != null) {
      return type;
    }

    return aTs.addType(aJCasClass.getName(), addTypeForJCasClass(aTs, aJCasClass.getSuperclass()));
  }

  /**
   * Class loader that signals when the given class is requested from it.
   */
  private static class SignallingClassLoader extends ClassLoader {
    private final String signalClassName;
    private final CountDownLatch signal;

    SignallingClassLoader(ClassLoader aParent, String aSignalClassName, CountDownLatch aSignal) {
      super(aParent);
      signalClassName = aSignalClassName;
      signal = aSignal;
    }

    @Override
    protected Class<?> loadClass(String aName, boolean aResolve) throws ClassNotFoundException {
      if (signalClassName.equals(aName)) {
        signal.countDown();
      }
      return super.loadClass(aName, aResolve);
    }
  }

  // Note: we deliberately do not assert on the absolute number of registered class loaders
  // (FSClassRegistry.clToType2JCasSize()). That cache is a process-wide static weak map shared with
  // all other tests running in the same JVM. Other test classes leave class loaders registered
  // there, and because the keys are weakly referenced they are reaped asynchronously by the GC -
  // which makes the absolute size non-deterministic and was the cause of flaky failures. Instead we
  // assert on the registration state of *our own* class loader, which we keep strongly reachable, so
  // it is immune to other class loaders being reaped.

  private AbstractBooleanAssert<?> assertClassLoaderRegistered(ClassLoader aClassLoader,
          String aDescription) {
    return assertThat(FSClassRegistry.isClToType2JCasRegistered(aClassLoader)) //
            .as(aDescription);
  }
}
