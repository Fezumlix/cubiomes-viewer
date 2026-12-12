#ifndef CLAPI_H
#define CLAPI_H

// Minimal OpenCL 1.2 API declarations, resolved at runtime from the system's
// OpenCL library (installed with the GPU driver). The viewer therefore needs no
// OpenCL headers or libraries to build, and runs normally without OpenCL.

#include <cstddef>
#include <cstdint>

#if defined(_WIN32)
#define CLAPI_CALL __stdcall
#else
#define CLAPI_CALL
#endif

typedef int32_t  cl_int;
typedef uint32_t cl_uint;
typedef uint64_t cl_ulong;
typedef cl_ulong cl_bitfield;
typedef cl_bitfield cl_device_type;
typedef cl_bitfield cl_mem_flags;
typedef cl_bitfield cl_command_queue_properties;
typedef cl_uint cl_platform_info;
typedef cl_uint cl_device_info;
typedef cl_uint cl_program_build_info;
typedef intptr_t cl_context_properties;
typedef cl_uint cl_bool;

typedef struct _cl_platform_id   *cl_platform_id;
typedef struct _cl_device_id     *cl_device_id;
typedef struct _cl_context       *cl_context;
typedef struct _cl_command_queue *cl_command_queue;
typedef struct _cl_mem           *cl_mem;
typedef struct _cl_program       *cl_program;
typedef struct _cl_kernel        *cl_kernel;
typedef struct _cl_event         *cl_event;

enum : cl_int { CL_SUCCESS = 0 };
enum : cl_bool { CL_FALSE = 0, CL_TRUE = 1 };
enum : cl_device_type { CL_DEVICE_TYPE_GPU = 1 << 2 };
enum : cl_mem_flags {
    CL_MEM_READ_WRITE = 1 << 0, CL_MEM_WRITE_ONLY = 1 << 1,
    CL_MEM_READ_ONLY = 1 << 2, CL_MEM_COPY_HOST_PTR = 1 << 5,
};
enum : cl_platform_info { CL_PLATFORM_NAME = 0x0902 };
enum : cl_device_info {
    CL_DEVICE_MAX_COMPUTE_UNITS = 0x1002, CL_DEVICE_LOCAL_MEM_SIZE = 0x1023,
    CL_DEVICE_NAME = 0x102B, CL_DEVICE_EXTENSIONS = 0x1030,
};
enum : cl_program_build_info { CL_PROGRAM_BUILD_LOG = 0x1183 };

struct ClApi
{
    cl_int (CLAPI_CALL *GetPlatformIDs)(cl_uint, cl_platform_id*, cl_uint*);
    cl_int (CLAPI_CALL *GetPlatformInfo)(cl_platform_id, cl_platform_info, size_t, void*, size_t*);
    cl_int (CLAPI_CALL *GetDeviceIDs)(cl_platform_id, cl_device_type, cl_uint, cl_device_id*, cl_uint*);
    cl_int (CLAPI_CALL *GetDeviceInfo)(cl_device_id, cl_device_info, size_t, void*, size_t*);
    cl_context (CLAPI_CALL *CreateContext)(const cl_context_properties*, cl_uint, const cl_device_id*,
        void (CLAPI_CALL *)(const char*, const void*, size_t, void*), void*, cl_int*);
    cl_command_queue (CLAPI_CALL *CreateCommandQueue)(cl_context, cl_device_id,
        cl_command_queue_properties, cl_int*);
    cl_program (CLAPI_CALL *CreateProgramWithSource)(cl_context, cl_uint, const char**,
        const size_t*, cl_int*);
    cl_int (CLAPI_CALL *BuildProgram)(cl_program, cl_uint, const cl_device_id*, const char*,
        void (CLAPI_CALL *)(cl_program, void*), void*);
    cl_int (CLAPI_CALL *GetProgramBuildInfo)(cl_program, cl_device_id, cl_program_build_info,
        size_t, void*, size_t*);
    cl_kernel (CLAPI_CALL *CreateKernel)(cl_program, const char*, cl_int*);
    cl_mem (CLAPI_CALL *CreateBuffer)(cl_context, cl_mem_flags, size_t, void*, cl_int*);
    cl_int (CLAPI_CALL *SetKernelArg)(cl_kernel, cl_uint, size_t, const void*);
    cl_int (CLAPI_CALL *EnqueueNDRangeKernel)(cl_command_queue, cl_kernel, cl_uint, const size_t*,
        const size_t*, const size_t*, cl_uint, const cl_event*, cl_event*);
    cl_int (CLAPI_CALL *EnqueueReadBuffer)(cl_command_queue, cl_mem, cl_bool, size_t, size_t,
        void*, cl_uint, const cl_event*, cl_event*);
    cl_int (CLAPI_CALL *ReleaseMemObject)(cl_mem);
    cl_int (CLAPI_CALL *ReleaseKernel)(cl_kernel);
    cl_int (CLAPI_CALL *ReleaseProgram)(cl_program);
    cl_int (CLAPI_CALL *ReleaseCommandQueue)(cl_command_queue);
    cl_int (CLAPI_CALL *ReleaseContext)(cl_context);

    /// Loads the OpenCL library once; returns nullptr if it is not available.
    static const ClApi *get();
};

#endif // CLAPI_H
