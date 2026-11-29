package kz.bejiihiu.tuff.compute.internal.spi;

/**
 * The no-authority admission port: every start is allowed and every release is ignored.
 *
 * <p>It exists for the same reason {@link LegacyComputeBudgetPort} does - an embedder that has no
 * thread layer still gets a working engine, sized and bounded by the engine alone. Nothing is faked:
 * "there is no external cap" is the truthful answer for that deployment.
 */
enum UnlimitedAdmissionPort implements ComputeAdmissionPort {

    /**
     * The one instance; the port is stateless.
     */
    INSTANCE;

    @Override
    public boolean tryAcquire() {
        return true;
    }

    @Override
    public void release() {
        // no permits are tracked, so there is nothing to give back
    }
}
