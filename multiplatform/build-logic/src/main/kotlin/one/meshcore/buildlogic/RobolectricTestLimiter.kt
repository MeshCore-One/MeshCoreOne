package one.meshcore.buildlogic

import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

abstract class RobolectricTestLimiter : BuildService<BuildServiceParameters.None>
