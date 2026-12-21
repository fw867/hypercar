package io.github.hypercar.spike;

interface IShortVideoKey {
    boolean isCurrent();
    boolean prepareSkip(String packageName, boolean exclusive);
}
