/*
 * Copyright (c) 2026 OBiBa. All rights reserved.
 *
 * This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.obiba.magma.support;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.obiba.magma.Datasource;
import org.obiba.magma.MagmaTest;
import org.obiba.magma.NoSuchValueSetException;
import org.obiba.magma.Timestamps;
import org.obiba.magma.ValueSet;
import org.obiba.magma.Variable;
import org.obiba.magma.VariableEntity;
import org.obiba.magma.type.TextType;

import static org.easymock.EasyMock.createMock;
import static org.fest.assertions.api.Assertions.assertThat;

public class AbstractValueTableVariableCacheTest extends MagmaTest {

  /**
   * A write that lands while a read is loading the old variable must win: the old one must not be cached.
   */
  @Test
  public void test_written_variable_wins_over_in_flight_load() throws Exception {
    Variable oldVariable = Variable.Builder.newVariable("V1", TextType.get(), "Participant").unit("old").build();
    Variable newVariable = Variable.Builder.newVariable("V1", TextType.get(), "Participant").unit("new").build();
    CountDownLatch loading = new CountDownLatch(1);
    CountDownLatch written = new CountDownLatch(1);

    AbstractValueTable table = new AbstractValueTable(createMock(Datasource.class), "T") {
      @Override
      protected Variable loadVariable(String variableName) {
        loading.countDown();
        try {
          written.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        return oldVariable; // read from storage before the write
      }

      @Override
      public ValueSet getValueSet(VariableEntity entity) throws NoSuchValueSetException {
        throw new UnsupportedOperationException();
      }

      @Override
      public Timestamps getTimestamps() {
        throw new UnsupportedOperationException();
      }
    };

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Variable> read = executor.submit(() -> table.getCachedVariable("V1"));
      assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
      table.cacheVariable(newVariable);
      written.countDown();
      read.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    assertThat(table.getCachedVariable("V1").getUnit()).isEqualTo("new");
  }
}
