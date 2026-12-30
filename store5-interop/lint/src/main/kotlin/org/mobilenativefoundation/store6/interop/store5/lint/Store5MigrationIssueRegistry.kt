package org.mobilenativefoundation.store6.interop.store5.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

/** Lists the checks that `store6-store5-interop` adds to Android lint. */
public class Store5MigrationIssueRegistry : IssueRegistry() {
    override val issues: List<Issue> = Store5MigrationDetector.ISSUES

    override val api: Int = CURRENT_API

    override val minApi: Int = MIN_API

    override val vendor: Vendor =
        Vendor(
            vendorName = "Store",
            identifier = "org.mobilenativefoundation.store:store6-store5-interop",
            feedbackUrl = "https://github.com/MobileNativeFoundation/Store/issues",
        )

    private companion object {
        // Android Gradle plugin 8.7, the oldest version that these checks were run with.
        const val MIN_API = 16
    }
}
