package com.sza.fastmediasorter.domain.usecase.apps

import com.sza.fastmediasorter.domain.model.launcher.AppCategoryCatalog
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryColor
import com.sza.fastmediasorter.domain.repository.AppCategoryRepository
import javax.inject.Inject

class ChangeAppCategoryColorUseCase @Inject constructor(
    private val repository: AppCategoryRepository,
) {
    suspend operator fun invoke(categoryId: String, color: AppCategoryColor): Result<AppCategoryCatalog> =
        repository.update { catalog ->
            val categories = catalog.categories.map { category ->
                if (category.id == categoryId) category.copy(color = color) else category
            }
            catalog.copy(categories = categories)
        }
}
