package local.oss.chronicle.features.update

object UpdateEligibility {
    fun isNewer(installedVersionCode: Int, candidateVersionCode: Int): Boolean =
        candidateVersionCode > installedVersionCode

    fun isCompatiblePackage(
        installedPackageId: String,
        candidatePackageId: String,
        isDebugBuild: Boolean,
    ): Boolean = candidatePackageId == installedPackageId ||
        (isDebugBuild && candidatePackageId == UpdateRepository.PUBLIC_PACKAGE_ID)
}
