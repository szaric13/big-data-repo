package dlsm.studenttests;

import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;

/**
 * Direktna proba PRODUKCIONOG Bloom reader-a (CP1-SST-002, "na nivou komponente"): otvara konačan {@code .sst} fajl istim kodom kao
 * engine ({@code SSTable.open}: potpuna validacija, pa dekodiranje Bloom oblasti) i pita učitani filter za proizvoljan ključ.
 *
 * <p><b>Kako se prelazi granica paketa.</b> {@code SSTable} i {@code BloomFilter} su paketno-privatni u {@code dlsm.engine}, a
 * izvršavač je u {@code dlsm.studenttests}. Ne dodaje se javni API u engine (zabranjeno ovim zadatkom) niti se filter
 * reimplementira (to ne bi bila proba PRODUKCIONOG reader-a). Zato se koristi refleksija nad classpath-om (bez JPMS modula
 * {@code setAccessible} je dozvoljen): {@code SSTable.open(Path,long)} → privatno polje {@code bloom} →
 * {@code BloomFilter.mightContain(String)}. Time se proverava stvarno dekodirani filter, a ne njegova kopija. Ograničenje:
 * proba zavisi od imena tih članova (promena imena se vidi kao {@link ScenarioFailure} sa jasnom porukom, ne kao tihi prolaz).
 */
final class SstBloomProbe implements Closeable {

    private final Object table;
    private final Object bloom;
    private final Method mightContain;
    private final Method closeMethod;

    private SstBloomProbe(Object table, Object bloom, Method mightContain, Method closeMethod) {
        this.table = table;
        this.bloom = bloom;
        this.mightContain = mightContain;
        this.closeMethod = closeMethod;
    }

    /** Otvara tabelu (potpuna validacija kao pri pokretanju); oštećena tabela daje {@link ScenarioFailure}, ne rezultat probe. */
    static SstBloomProbe open(Path sstFile, long tableId) {
        try {
            Class<?> sst = Class.forName("dlsm.engine.SSTable");
            Method open = sst.getDeclaredMethod("open", Path.class, long.class);
            open.setAccessible(true);
            Object table = open.invoke(null, sstFile, tableId);
            Field f = sst.getDeclaredField("bloom");
            f.setAccessible(true);
            Object bloom = f.get(table);
            Method might = bloom.getClass().getDeclaredMethod("mightContain", String.class);
            might.setAccessible(true);
            Method close = sst.getMethod("close");
            close.setAccessible(true);
            return new SstBloomProbe(table, bloom, might, close);
        } catch (InvocationTargetException e) {
            throw new ScenarioFailure("the production reader rejected " + sstFile.getFileName() + ": " + e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new ScenarioFailure("the production Bloom reader could not be reached by reflection (SSTable.open / bloom / mightContain): " + e);
        }
    }

    /** {@code true} = "možda prisutan", {@code false} = "sigurno odsutan" prema produkcionom filteru. */
    boolean mightContain(String key) {
        try {
            return (boolean) mightContain.invoke(bloom, key);
        } catch (ReflectiveOperationException e) {
            throw new ScenarioFailure("the production Bloom probe failed: " + e);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            closeMethod.invoke(table);
        } catch (InvocationTargetException e) {
            throw new IOException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IOException(e);
        }
    }
}
