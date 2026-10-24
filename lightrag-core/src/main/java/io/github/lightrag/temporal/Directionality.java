package io.github.lightrag.temporal;

public enum Directionality {
    DIRECTED,
    UNDIRECTED,
    SYMMETRIC;

    public boolean isSymmetric() {
        return this != DIRECTED;
    }
}
