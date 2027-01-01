# SMB2/3 client of the SMB file system (SmbFs.cpp), static in Fermata. NTLMSSP
# only: no Kerberos, DCE/RPC, QUIC or RDMA. Expects DEPS_SRC from whisper.cmake.
set(BUILD_SHARED_LIBS OFF)
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
foreach(
  _opt
  ENABLE_EXAMPLES
  ENABLE_UTILS
  ENABLE_LIBKRB5
  ENABLE_GSSAPI
  ENABLE_LIBDCERPC
  ENABLE_LIBQUIC
  ENABLE_RDMA
  ENABLE_OPENSSL)
  set(${_opt}
      OFF
      CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${DEPS_SRC}/libsmb2 ${CMAKE_BINARY_DIR}/libsmb2
                 EXCLUDE_FROM_ALL)
unset(BUILD_SHARED_LIBS)
