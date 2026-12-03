# dolg-book — карта репозитория

«Расчёт» — Android-книга долгов с локальной SQLite и Rust JNI. Карта охватывает основные точки входа ветки `main`.

## Где искать по задаче

| Задача | С чего начать |
|---|---|
| Хранение книги и Android-интерфейс | [LedgerStore.kt](android/app/src/main/kotlin/dev/ventry/raschet/LedgerStore.kt) → [MainActivity.java](android/app/src/main/java/dev/ventry/raschet/MainActivity.java) |
| Общая книга и роли | [SharedBookTeamRepository.kt](android/app/src/main/kotlin/dev/ventry/raschet/sync/SharedBookTeamRepository.kt) → [SharedBookSessionInstrumentedTest.kt](android/app/src/androidTest/kotlin/dev/ventry/raschet/SharedBookSessionInstrumentedTest.kt) → [SHARED-BOOK-OUTBOX.md](docs/SHARED-BOOK-OUTBOX.md) |
| Финансовое ядро и JNI | [Ядро](rust-core/src/lib.rs) → [JNI](rust-core/jni/src/lib.rs) → [ledger-contract.yml](.github/workflows/ledger-contract.yml) |
| Подписанная версия и статус | [release-profile.properties](android/release-profile.properties) → [CONTINUATION.md](docs/CONTINUATION.md) → [RASCHET-ACCEPTANCE.md](docs/RASCHET-ACCEPTANCE.md) |

## Дерево ключевых файлов

- [.github/workflows/](.github/workflows)
  - [ledger-contract.yml](.github/workflows/ledger-contract.yml)
- [android/](android)
  - [app/src/](android/app/src)
    - [androidTest/kotlin/dev/ventry/raschet/SharedBookSessionInstrumentedTest.kt](android/app/src/androidTest/kotlin/dev/ventry/raschet/SharedBookSessionInstrumentedTest.kt)
    - [main/](android/app/src/main)
      - [java/dev/ventry/raschet/MainActivity.java](android/app/src/main/java/dev/ventry/raschet/MainActivity.java)
      - [kotlin/dev/ventry/raschet/](android/app/src/main/kotlin/dev/ventry/raschet)
        - [LedgerStore.kt](android/app/src/main/kotlin/dev/ventry/raschet/LedgerStore.kt)
        - [sync/SharedBookTeamRepository.kt](android/app/src/main/kotlin/dev/ventry/raschet/sync/SharedBookTeamRepository.kt)
  - [release-profile.properties](android/release-profile.properties)
- [docs/](docs)
  - [CONTINUATION.md](docs/CONTINUATION.md)
  - [RASCHET-ACCEPTANCE.md](docs/RASCHET-ACCEPTANCE.md)
  - [SHARED-BOOK-OUTBOX.md](docs/SHARED-BOOK-OUTBOX.md)
- [PROJECT.md](PROJECT.md)
- [README.md](README.md)
- [rust-core/](rust-core)
  - [jni/src/lib.rs](rust-core/jni/src/lib.rs)
  - [src/lib.rs](rust-core/src/lib.rs)

## Как продолжить работу

Чтобы посмотреть остальные отслеживаемые файлы выбранной части проекта, выполните из корня:

```sh
git ls-files -- android/app/src/main/kotlin/dev/ventry/raschet
```

Структура сверена с коммитом `6de0dc503f95`. При продолжении в другой ревизии проверьте, какие пути добавились, исчезли или переехали:

```sh
git diff --name-status --diff-filter=ADR -M 6de0dc503f95 HEAD
```

При переносе указанного файла или появлении нового основного модуля обновите его маршрут в этой карте вместе с изменением.
