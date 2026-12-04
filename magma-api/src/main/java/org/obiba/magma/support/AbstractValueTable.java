/*
 * Copyright (c) 2019 OBiBa. All rights reserved.
 *
 * This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.obiba.magma.support;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.UncheckedExecutionException;
import org.obiba.magma.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotNull;
import java.util.*;
import java.util.concurrent.TimeUnit;

public abstract class AbstractValueTable implements ValueTable, Initialisable {

  private static final Logger log = LoggerFactory.getLogger(AbstractValueTable.class);

  public static final String READ_DATA_POINTS_COUNT_KEY = "readDataPointsCount";

  private static final int DEFAULT_MAX_DATA_POINTS = 100000;

  @NotNull
  private final Datasource datasource;

  @NotNull
  protected String name;

  private final Map<String, VariableValueSource> sources = new LinkedHashMap<>();

  /**
   * Variables loaded on demand with {@link #loadVariable(String)}, so that the heap does not grow with the
   * dictionary size. ponytail: per-table bound, not global; share one cache if many large tables are read at once.
   */
  private final LoadingCache<String, Variable> variableCache = CacheBuilder.newBuilder()
      .maximumSize(10_000)
      .expireAfterAccess(10, TimeUnit.MINUTES)
      .build(CacheLoader.from(this::loadVariable));

  private VariableEntityProvider variableEntityProvider;

  private int entityBatchSize = 0;

  private int maxDataPoints = 0;

  @SuppressWarnings("ConstantConditions")
  public AbstractValueTable(@NotNull Datasource datasource, @NotNull String name,
                            @Nullable VariableEntityProvider variableEntityProvider) {
    if (datasource == null) throw new IllegalArgumentException("datasource cannot be null");
    if (name == null) throw new IllegalArgumentException("name cannot be null");
    this.datasource = datasource;
    this.name = name;
    this.variableEntityProvider = variableEntityProvider;
  }

  public AbstractValueTable(Datasource datasource, String name) {
    this(datasource, name, null);
  }

  @Override
  @NotNull
  public String getName() {
    return name;
  }

  @Override
  public String getEntityType() {
    return getVariableEntityProvider().getEntityType();
  }

  @Override
  public boolean isForEntityType(String entityType) {
    return Objects.equals(getEntityType(), entityType);
  }

  @Override
  public Datasource getDatasource() {
    return datasource;
  }

  @Override
  public boolean hasValueSet(VariableEntity entity) {
    return getVariableEntityProvider().getVariableEntities().contains(entity);
  }

  @Override
  public List<VariableEntity> getVariableEntities() {
    return variableEntityProvider.getVariableEntities();
  }

  @Override
  public Iterable<ValueSet> getValueSets() {
    return getValueSets(getVariableEntityProvider().getVariableEntities());
  }

  @Override
  public Iterable<ValueSet> getValueSets(Iterable<VariableEntity> entities) {
    return () -> new ValueSetIterator(entities);
  }

  @Override
  public boolean canDropValueSets() {
    return false;
  }

  @Override
  public void dropValueSets() {
    throw new UnsupportedOperationException(
        "Cannot drop value sets from a '" + getDatasource().getType() + "' table.");
  }

  /**
   * Simple implementation of a value set fetcher; a more specific one would fetch value sets in a bulk query.
   *
   * @param entities
   * @return
   */
  protected ValueSetBatch getValueSetsBatch(final List<VariableEntity> entities) {
    return () -> {
      ImmutableList.Builder<ValueSet> builder = ImmutableList.builder();
      for (VariableEntity entity : entities) {
        builder.add(getValueSet(entity));
      }
      return builder.build();
    };
  }

  @Override
  public boolean hasVariable(String variableName) {
    return sources.containsKey(variableName);
  }

  @Override
  public Variable getVariable(String variableName) {
    return getVariableValueSource(variableName).getVariable();
  }

  @Override
  public Value getValue(Variable variable, ValueSet valueSet) {
    return getVariableValueSource(variable.getName()).getValue(valueSet);
  }

  @Override
  public Set<Variable> getVariables() {
    Map<String, Variable> loaded = loadVariables();
    List<Variable> variables = Lists.newArrayList();
    for (VariableValueSource source : getSources()) {
      Variable variable = loaded == null ? null : loaded.get(source.getName());
      if (variable == null) variable = source.getVariable();
      if (variable != null) variables.add(variable);
    }
    return ImmutableSet.copyOf(variables);
  }

  @Override
  public VariableValueSource getVariableValueSource(String variableName) throws NoSuchVariableException {
    VariableValueSource variableValueSource = sources.get(variableName);
    if (variableValueSource == null) {
      throw new NoSuchVariableException(getName(), variableName);
    }

    return variableValueSource;
  }

  @Override
  public void initialise() {
    Initialisables.initialise(getSources());
  }

  protected void addVariableValueSources(VariableValueSourceFactory factory) {
    for (VariableValueSource variableValueSource : factory.createSources()) {
      sources.put(variableValueSource.getName(), variableValueSource);
    }
  }

  protected void addVariableValueSources(Collection<VariableValueSource> sourcesToAdd) {
    List<VariableValueSource> list = Lists.newArrayList(sources.values());
    for (VariableValueSource variableValueSource : sourcesToAdd) {
      int index = list.indexOf(variableValueSource);
      if (index >= 0) {
        list.remove(index);
        list.add(index, variableValueSource);
      } else {
        list.add(variableValueSource);
      }
    }
    sources.clear();
    for (VariableValueSource variableValueSource : list) {
      sources.put(variableValueSource.getName(), variableValueSource);
    }
  }

  protected void addVariableValueSource(VariableValueSource source) {
    sources.put(source.getName(), source);
  }

  protected void removeVariableValueSource(String variableName) {
    sources.remove(variableName);
    invalidateCachedVariable(variableName);
  }

  /**
   * Load a variable from the table's storage, for tables whose variable value sources use
   * {@link #getCachedVariable(String)} instead of holding their variable.
   */
  protected Variable loadVariable(String variableName) {
    throw new UnsupportedOperationException("Variables of table '" + getName() + "' are not loaded on demand");
  }

  /**
   * Load all the variables of the table's storage at once, by name, without filling the variable cache. Used by
   * {@link #getVariables()} in place of loading each variable on demand; sources whose variable is not in the map
   * provide it themselves. Returns null when not supported.
   */
  @Nullable
  protected Map<String, Variable> loadVariables() {
    return null;
  }

  protected Variable getCachedVariable(String variableName) {
    try {
      return variableCache.getUnchecked(variableName);
    } catch (UncheckedExecutionException e) {
      if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
      throw e;
    }
  }

  protected void invalidateCachedVariable(String variableName) {
    variableCache.invalidate(variableName);
  }

  /**
   * Cache the variable as just written. Unlike {@link #invalidateCachedVariable(String)}, a put discards a load
   * that is in flight, so a read that started before the write cannot cache the old version.
   */
  protected void cacheVariable(Variable variable) {
    variableCache.put(variable.getName(), variable);
  }

  protected void removeVariableValueSources(Iterable<VariableValueSource> sourcesToRemove) {
    for (VariableValueSource variableValueSource : sourcesToRemove) {
      removeVariableValueSource(variableValueSource.getVariable().getName());
    }
  }

  protected void setVariableEntityProvider(@NotNull VariableEntityProvider variableEntityProvider) {
    //noinspection ConstantConditions
    if (variableEntityProvider == null) throw new IllegalArgumentException("variableEntityProvider cannot be null");
    this.variableEntityProvider = variableEntityProvider;
  }

  @NotNull
  protected VariableEntityProvider getVariableEntityProvider() {
    if (variableEntityProvider == null) throw new IllegalArgumentException("variableEntityProvider cannot be null");
    return variableEntityProvider;
  }

  protected Set<VariableValueSource> getSources() {
    return ImmutableSet.copyOf(sources.values());
  }

  protected void clearSources() {
    sources.clear();
    variableCache.invalidateAll();
  }

  @Override
  public boolean isView() {
    return false;
  }

  @Override
  public Timestamps getValueSetTimestamps(VariableEntity entity) throws NoSuchValueSetException {
    return getValueSet(entity).getTimestamps();
  }

  @Override
  public Iterable<Timestamps> getValueSetTimestamps(Iterable<VariableEntity> entities) {
    List<Timestamps> timestamps = Lists.newArrayList();
    for (VariableEntity entity : entities) {
      timestamps.add(getValueSetTimestamps(entity));
    }
    return timestamps;
  }

  @Override
  public String getTableReference() {
    return ValueTable.Reference.getReference(getDatasource() == null ? "null" : getDatasource().getName(), getName());
  }

  @Override
  public int getVariableCount() {
    return getVariables().size();
  }

  @Override
  public int getVariableEntityCount() {
    return getVariableEntities().size();
  }

  @Override
  public int hashCode() {
    return Objects.hash(datasource, name);
  }

  @Override
  public boolean equals(Object obj) {
    if (this == obj) {
      return true;
    }
    if (obj == null || getClass() != obj.getClass()) {
      return false;
    }
    AbstractValueTable other = (AbstractValueTable) obj;
    return Objects.equals(datasource, other.datasource) && Objects.equals(name, other.name);
  }

  @Override
  public int getVariableEntityBatchSize() {
    synchronized (this) {
      if (entityBatchSize == 0) {
        int variableCount = getVariableCount();
        entityBatchSize = Math.max(1, variableCount == 0 ? 1 : getMaxDataPoints() / variableCount);
        log.info("Entity batch size for {}: {}", getName(), entityBatchSize);
      }
    }
    return entityBatchSize;
  }

  protected void setVariableEntityBatchSize(int entityBatchSize) {
    this.entityBatchSize = entityBatchSize;
  }

  @Deprecated
  protected void setEntityBatchSize(int entityBatchSize) {
    setVariableEntityBatchSize(entityBatchSize);
  }

  private int getMaxDataPoints() {
    if (maxDataPoints == 0) {
      if (MagmaEngine.get().hasExtension(MagmaParametersExtension.class)) {
        MagmaParametersExtension paramsExt = MagmaEngine.get().getExtension(MagmaParametersExtension.class);
        if (paramsExt.hasParameter(READ_DATA_POINTS_COUNT_KEY)) {
          try {
            maxDataPoints = paramsExt.getParameterInteger(READ_DATA_POINTS_COUNT_KEY);
          } catch (Exception e) {
            maxDataPoints = DEFAULT_MAX_DATA_POINTS;
          }
        }
      }
    }
    if (maxDataPoints <= 0) {
      maxDataPoints = DEFAULT_MAX_DATA_POINTS;
    }
    return maxDataPoints;
  }

  /**
   * Lazy iterator of value sets: will make batch queries for extracting value sets.
   */
  private class ValueSetIterator implements Iterator<ValueSet> {

    private final Iterator<List<VariableEntity>> partitions;

    private Iterator<ValueSet> currentBatch;

    public ValueSetIterator(Iterable<VariableEntity> entities) {
      this.partitions = Iterables.partition(entities, getVariableEntityBatchSize()).iterator();
    }

    @Override
    public boolean hasNext() {
      synchronized (partitions) {
        return partitions.hasNext() || (currentBatch != null && currentBatch.hasNext());
      }
    }

    @Override
    public ValueSet next() {
      synchronized (partitions) {
        if (currentBatch == null || !currentBatch.hasNext()) {
          currentBatch = getValueSetsBatch(partitions.next()).getValueSets().iterator();
        }
        return currentBatch.next();
      }
    }
  }
}
