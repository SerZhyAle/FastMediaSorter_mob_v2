package com.sza.fastmediasorter.ui.launcher.menu

import com.sza.fastmediasorter.domain.usecase.apps.ChangeAppCategoryColorUseCase
import com.sza.fastmediasorter.domain.usecase.apps.RenameAppCategoryUseCase
import javax.inject.Inject

class AppCategoryEditUseCases @Inject constructor(
    val rename: RenameAppCategoryUseCase,
    val changeColor: ChangeAppCategoryColorUseCase,
)
